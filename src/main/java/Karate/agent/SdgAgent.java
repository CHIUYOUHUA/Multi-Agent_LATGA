package Karate.agent;

import Karate.micro.MicroTargets;
import Karate.tools.ParamRowValidator;
import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;
import Karate.tools.SwaggerSpec;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 使用者沒有服務相依圖（SDG）時，用 AI 讀專案程式產生一份。
 *
 * <ol>
 *   <li>挑原始碼：跳過測試、建置產物和 Swagger 本身；有 HTTP 呼叫、提到別的服務的檔案優先，總長度有上限</li>
 *   <li>AI 讀每個服務的操作（Swagger）、ODG 裡跨服務的邊（線索）和原始碼，提出相依，每條附上引用的程式碼</li>
 *   <li>程式檢查每一條，分成三種：
 *     <ul>
 *       <li>已確認：操作、參數、資源都在 Swagger 裡，引用的程式碼也真的在那個檔案裡</li>
 *       <li>可疑：Swagger 檢查通過，但檔案裡找不到引用的程式碼（AI 可能編的），預設不放進 SDG，由使用者決定</li>
 *       <li>不收：操作、參數或資源不在 Swagger 裡，或服務名稱不對（照這條產生的測試一定是錯的）</li>
 *     </ul>
 *   </li>
 *   <li>SDG 檔只放已確認的；使用者在頁面上勾選後下載或直接拿去用</li>
 * </ol>
 * 這一步讀了原始碼，是白箱資訊；產生測試的部分仍然只看 Swagger。SDG 的定義見 Ma et al. 2018；
 * 用 LLM 讀程式找相依、再用程式檢查，是我們自己的做法。
 */
public final class SdgAgent {

    public interface Assistant {
        String generate(String request);
    }

    public enum Status { CONFIRMED, SUSPICIOUS, REJECTED }

    /** AI 提出的一條相依和程式檢查的結果。param、resource 是 null 的是「呼叫」。 */
    public record Checked(String from, String operation, String param, String to, String resource,
                          String file, String quote, Status status, String reason) {
        public boolean reference() {
            return param != null && resource != null;
        }

        public String describe() {
            return reference() ? from + "." + operation + " 的 " + param + " → " + to + " " + resource
                    : from + "." + operation + " → " + to + "（呼叫）";
        }
    }

    /**
     * @param sdg          SDG 檔的內容（只有已確認的）
     * @param filesUsed    送給 AI 的原始碼
     * @param filesSkipped 沒有送的原始碼和原因
     */
    public record Result(List<Checked> edges, List<String> notes, List<String> filesUsed, List<String> filesSkipped, String sdg) {}

    /** 送給 AI 的原始碼總長度上限（字元）。超過時有 HTTP 呼叫、提到別的服務的檔案先送。 */
    static final int MAX_SOURCE_CHARS = 150_000;
    /** 單一檔案的上限：太大的多半是產生的程式或資料。 */
    static final int MAX_FILE_CHARS = 40_000;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> CODE = Set.of("java", "kt", "kts", "scala", "groovy", "js", "jsx", "mjs", "cjs", "ts", "tsx",
            "py", "go", "rb", "php", "cs", "rs", "ex", "exs");
    private static final Set<String> CONFIG = Set.of("yml", "yaml", "properties", "toml", "conf", "env", "ini");
    private static final Pattern SKIP_DIR = Pattern.compile("(^|/)(test|tests|__tests__|spec|node_modules|target|build|dist|out|bin|obj|"
            + "vendor|\\.git|\\.idea|\\.vscode|__pycache__|\\.gradle|\\.mvn)(/|$)", Pattern.CASE_INSENSITIVE);
    /** 常見的 HTTP 用戶端寫法（各種語言），只用來排先後，不影響收不收。 */
    private static final Pattern HTTP_CLIENT = Pattern.compile("RestTemplate|WebClient|RestClient|FeignClient|HttpClient|HttpRequest|"
            + "HttpURLConnection|OkHttp|Retrofit|fetch\\(|axios|requests\\.(get|post|put|patch|delete)|httpx|aiohttp|urllib|"
            + "http\\.(Get|Post|NewRequest)|resty|Faraday|Net::HTTP|Guzzle|curl_|reqwest|https?://");

    private final Assistant assistant;

    public SdgAgent(ChatModel model) {
        this(model == null ? null : AiServices.builder(Assistant.class).chatModel(model)
                .systemMessageProvider(id -> AgentPrompts.request(AgentPrompts.SDG_GENERATE, "system")).build());
    }

    /** 測試用：直接給 Assistant。 */
    public SdgAgent(Assistant assistant) {
        this.assistant = assistant;
    }

    /**
     * @param services 每個服務的 Swagger（檔名 → 內容），檔名就是服務名稱
     * @param odg      整個系統的 ODG，可以是 null
     * @param sources  專案程式（相對路徑 → 內容）
     */
    public Result generate(Map<String, String> services, String odg, Map<String, String> sources) {
        if (assistant == null) throw new IllegalStateException("沒有設定 Agent 模型（application.properties 的 llm.api 和金鑰），不能用 AI 生成 SDG");
        if (services == null || services.size() < 2) throw new IllegalArgumentException("要有兩份以上服務的 Swagger 才有服務之間的相依");
        if (sources == null || sources.isEmpty()) throw new IllegalArgumentException("沒有上傳專案程式");
        Map<String, SwaggerSpec> specs = new LinkedHashMap<>();
        for (Map.Entry<String, String> s : services.entrySet()) {
            MicroTargets.Target t = MicroTargets.target(MicroTargets.serviceName(s.getKey()), s.getKey(), s.getValue(), null);
            specs.put(t.name(), SwaggerSpec.parse(t.swagger()));
        }
        List<String> used = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        Map<String, String> picked = pick(sources, specs, used, skipped);
        if (picked.isEmpty()) throw new IllegalArgumentException("上傳的檔案裡沒有原始碼（" + String.join("、", skipped) + "）");

        String reply = assistant.generate(AgentPrompts.request(AgentPrompts.SDG_GENERATE, "request",
                "services", servicesText(specs), "odg", odgText(odg, specs), "sources", sourcesText(picked)));
        List<String> notes = new ArrayList<>();
        List<Checked> edges = new ArrayList<>();
        try {
            JsonNode root = JSON.readTree(ParamJson.extract(reply));
            Set<String> seen = new LinkedHashSet<>();
            for (JsonNode d : root.path("dependencies")) {
                Checked c = check(d, specs, sources);
                if (seen.add(c.from() + "|" + c.operation() + "|" + c.param() + "|" + c.to() + "|" + c.resource())) edges.add(c);
            }
        } catch (Exception e) {
            notes.add("AI 的回覆不是 JSON：" + e.getMessage());
        }
        edges.sort(Comparator.comparing(Checked::status));
        return new Result(edges, notes, used, skipped, sdg(edges, used.size()));
    }

    // ── 挑原始碼 ──

    static Map<String, String> pick(Map<String, String> sources, Map<String, SwaggerSpec> specs, List<String> used, List<String> skipped) {
        Set<String> hints = new LinkedHashSet<>(specs.keySet());          // 服務名稱和每個服務的路徑開頭
        for (SwaggerSpec s : specs.values()) for (String p : s.paths()) hints.add(prefix(p));
        hints.removeIf(h -> h.length() < 3);
        record Candidate(String path, String text, int score) {}
        List<Candidate> candidates = new ArrayList<>();
        for (Map.Entry<String, String> f : sources.entrySet()) {
            String path = f.getKey().replace('\\', '/');
            String ext = path.contains(".") ? path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT) : "";
            String text = f.getValue();
            if (SKIP_DIR.matcher(path).find()) { skipped.add(path + "（測試或建置產物）"); continue; }
            if (!CODE.contains(ext) && !CONFIG.contains(ext)) continue;   // 圖片、文件、Swagger 本身都不送，也不列
            if (CONFIG.contains(ext) && text.matches("(?s)\\s*(openapi|swagger)\\s*:.*")) { skipped.add(path + "（Swagger）"); continue; }
            if (text.length() > MAX_FILE_CHARS) { skipped.add(path + "（檔案太大）"); continue; }
            int score = (HTTP_CLIENT.matcher(text).find() ? 2 : 0) + (CONFIG.contains(ext) ? 1 : 0);
            for (String h : hints) if (text.contains(h)) { score++; break; }
            candidates.add(new Candidate(path, text, score));
        }
        candidates.sort(Comparator.comparingInt((Candidate c) -> -c.score()).thenComparing(Candidate::path));
        Map<String, String> out = new LinkedHashMap<>();
        int total = 0;
        for (Candidate c : candidates) {
            if (total + c.text().length() > MAX_SOURCE_CHARS) { skipped.add(c.path() + "（超過總長度上限）"); continue; }
            out.put(c.path(), c.text());
            used.add(c.path());
            total += c.text().length();
        }
        return out;
    }

    /** 路徑開頭的固定部分：/api/students/{id} → /api/students */
    private static String prefix(String path) {
        int brace = path.indexOf('{');
        String p = brace < 0 ? path : path.substring(0, brace);
        return p.replaceAll("/+$", "");
    }

    // ── 給 AI 的內容 ──

    private static String servicesText(Map<String, SwaggerSpec> specs) {
        StringBuilder b = new StringBuilder();
        specs.forEach((name, spec) -> {
            b.append("服務 ").append(name).append("：\n");
            for (SwaggerSpec.Endpoint ep : spec.endpoints()) {
                List<String> params = new ArrayList<>();
                for (ParamConstraint p : ParamRowValidator.rowParams(ep)) params.add(p.name + "（" + p.in + "）");
                b.append("- ").append(ep.key).append(params.isEmpty() ? "" : "　參數：" + String.join("、", params)).append('\n');
            }
        });
        return b.toString().trim();
    }

    /** ODG 裡兩端在不同服務的邊。 */
    static String odgText(String odg, Map<String, SwaggerSpec> specs) {
        if (odg == null || odg.isBlank()) return "（沒有提供 ODG）";
        Map<String, String> owner = new HashMap<>();
        Set<String> shared = new LinkedHashSet<>();
        specs.forEach((name, spec) -> {
            for (SwaggerSpec.Endpoint ep : spec.endpoints()) if (owner.putIfAbsent(ep.key, name) != null) shared.add(ep.key);
        });
        shared.forEach(owner::remove);                        // 兩個服務都有的操作分不出是誰的
        JsonNode root = MicroTargets.read(odg);
        Map<Integer, String> label = new HashMap<>();
        for (JsonNode n : root.path("nodes")) label.put(n.path("id").asInt(), n.path("label").asText());
        StringBuilder b = new StringBuilder();
        for (JsonNode e : root.path("edges")) {
            String from = label.get(e.path("from").asInt()), to = label.get(e.path("to").asInt());
            String fs = owner.get(from), ts = owner.get(to);
            if (fs == null || ts == null || fs.equals(ts)) continue;
            b.append("- ").append(from).append("（").append(fs).append("）用到 ").append(to).append("（").append(ts).append("）的 ")
                    .append(e.path("label").asText("?")).append('\n');
        }
        return b.length() == 0 ? "（ODG 裡沒有跨服務的邊）" : b.toString().trim();
    }

    private static String sourcesText(Map<String, String> picked) {
        StringBuilder b = new StringBuilder();
        picked.forEach((path, text) -> b.append("=== 檔案：").append(path).append(" ===\n").append(text).append("\n\n"));
        return b.toString().trim();
    }

    // ── 檢查 ──

    static Checked check(JsonNode d, Map<String, SwaggerSpec> specs, Map<String, String> sources) {
        String from = text(d, "from"), to = text(d, "to"), param = text(d, "param"), resource = text(d, "resource");
        String operation = normalizeOperation(text(d, "operation"));
        String file = text(d.path("evidence"), "file"), quote = text(d.path("evidence"), "quote");
        boolean reference = param != null || resource != null;
        java.util.function.Function<String, Checked> reject = why ->
                new Checked(from, operation, param, to, resource, file, quote, Status.REJECTED, why);

        SwaggerSpec caller = from == null ? null : specs.get(from);
        if (caller == null) return reject.apply("沒有叫 " + from + " 的服務");
        if (from.equals(to)) return reject.apply("同一個服務自己的呼叫");
        SwaggerSpec.Endpoint ep = operation == null ? null : caller.endpoint(operation);
        if (ep == null) return reject.apply(from + " 的 Swagger 沒有 " + operation);
        if (reference) {
            if (param == null || resource == null) return reject.apply("參照要同時有 param 和 resource");
            SwaggerSpec owner = to == null ? null : specs.get(to);
            if (owner == null) return reject.apply("沒有叫 " + to + " 的服務（參照一定要是有 Swagger 的服務）");
            if (ep.param(param) == null) return reject.apply(operation + " 沒有參數 " + param);
            if (!owner.paths().contains(resource)) return reject.apply(to + " 的 Swagger 沒有路徑 " + resource);
            if (!resource.matches(".*/\\{[^/}]+}$")) return reject.apply(resource + " 不是代表一筆資料的路徑（最後一段要是 {id}）");
        } else if (to == null || to.isBlank()) {
            return reject.apply("沒有寫呼叫哪個服務");
        }
        String found = evidence(file, quote, sources);
        String note = !reference && !specs.containsKey(to) ? "；" + to + " 沒有上傳 Swagger，只記錄呼叫" : "";
        return found == null
                ? new Checked(from, operation, param, to, resource, file, quote, Status.CONFIRMED, "程式碼找到引用的那一行" + note)
                : new Checked(from, operation, param, to, resource, file, quote, Status.SUSPICIOUS, found + note);
    }

    /** 引用的程式碼在檔案裡找得到時回傳 null，否則回傳原因。空白不算差別。 */
    static String evidence(String file, String quote, Map<String, String> sources) {
        if (file == null || quote == null) return "AI 沒有附引用的程式碼";
        String q = squeeze(quote);
        if (q.length() < 8) return "引用的程式碼太短，不能當證據";
        String norm = file.replace('\\', '/');
        String text = sources.get(norm);
        if (text == null)                                    // AI 常常只寫檔名或少寫開頭的資料夾
            for (Map.Entry<String, String> s : sources.entrySet())
                if (s.getKey().replace('\\', '/').endsWith("/" + norm.replaceAll("^/+", ""))) { text = s.getValue(); break; }
        if (text == null) return "沒有這個檔案：" + file;
        return squeeze(text).contains(q) ? null : "檔案裡找不到引用的程式碼";
    }

    private static String squeeze(String s) {
        return s.replaceAll("\\s+", "");
    }

    private static String normalizeOperation(String op) {
        if (op == null) return null;
        String[] parts = op.trim().split("\\s+", 2);
        return parts.length < 2 ? op.trim() : parts[0].toUpperCase(Locale.ROOT) + " " + parts[1].trim();
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.path(field);
        return v.isMissingNode() || v.isNull() || v.asText().isBlank() ? null : v.asText().trim();
    }

    // ── SDG 檔 ──

    /** SDG 檔：只放已確認的；格式和使用者自己給的一樣，多了 evidence。 */
    static String sdg(List<Checked> edges, int files) {
        ObjectNode root = JSON.createObjectNode();
        long ok = edges.stream().filter(e -> e.status() == Status.CONFIRMED).count();
        long suspicious = edges.stream().filter(e -> e.status() == Status.SUSPICIOUS).count();
        root.put("description", "LATGA 用 AI 讀專案程式產生（白箱資訊，讀了 " + files + " 個檔案）：已確認 " + ok + " 條；可疑 " + suspicious
                + " 條沒有放進來，要的話在頁面上勾選。有 param 和 resource 的是資料參照（產生跨服務測試），沒有的是單純的呼叫（只記錄）。");
        ArrayNode deps = root.putArray("dependencies");
        for (Checked e : edges) if (e.status() == Status.CONFIRMED) deps.add(node(e));
        try {
            return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static ObjectNode node(Checked e) {
        ObjectNode n = JSON.createObjectNode();
        n.put("from", e.from());
        n.put("operation", e.operation());
        if (e.reference()) n.put("param", e.param());
        n.put("to", e.to());
        if (e.reference()) n.put("resource", e.resource());
        if (e.file() != null || e.quote() != null) {
            ObjectNode ev = n.putObject("evidence");
            ev.put("file", e.file());
            ev.put("quote", e.quote());
        }
        return n;
    }
}
