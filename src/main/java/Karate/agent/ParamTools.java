package Karate.agent;

import Karate.tools.ApiAuth;
import Karate.tools.ApiProbe;
import Karate.tools.DeclaredParam;
import Karate.tools.ParamCandidateFinder;
import Karate.tools.ParamRowValidator;
import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;
import Karate.tools.SwaggerSpec;
import Karate.tools.TestRow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 參數 Agent 可以呼叫的工具。一個端點一個實例（收集到的列放在 rows）。
 *
 * 判斷值合不合理的邏輯全部在程式（ParamConstraint / ParamCandidateFinder / ParamRowValidator），
 * Agent 負責決定要用哪些值，但只有 submitRows 驗證過的列才會進參數表。
 * 工具不丟例外：錯誤用文字回傳，Agent 看得懂才能自己修正。
 */
public final class ParamTools {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_BODY_CHARS = 200_000;
    private static final int MAX_HARVEST = 40;
    private static final int MAX_DECLARED = 5;
    private static final int MAX_PROBES = 8;
    private static final Set<String> DECLARABLE_TYPES = Set.of("string", "integer", "number", "boolean");

    private final SwaggerSpec spec;
    private final SwaggerSpec.Endpoint endpoint;
    private final boolean allow5xx;
    private final boolean hasUserRules;
    private final int minPositive;
    private final int minNegative;
    private final Map<String, TestRow> rows = new LinkedHashMap<>();
    private final Map<String, DeclaredParam> declared = new LinkedHashMap<>();
    /** 「類別|參數」：Agent 已經給過程式候選值以外的值 */
    private final Set<String> agentExtras = new LinkedHashSet<>();
    /** Agent 為提出的參數送出的列：參數名稱 → 列，確認存在才會進參數表 */
    private final Map<String, List<TestRow>> declaredRows = new LinkedHashMap<>();
    private int rejected = 0;
    private int probes = 0;

    public ParamTools(SwaggerSpec spec, SwaggerSpec.Endpoint endpoint,
                      boolean allow5xx, boolean hasUserRules, int minPositive, int minNegative) {
        this.spec = spec;
        this.endpoint = endpoint;
        this.allow5xx = allow5xx;
        this.hasUserRules = hasUserRules;
        this.minPositive = minPositive;
        this.minNegative = minNegative;
    }

    public List<TestRow> rows()  { return new ArrayList<>(rows.values()); }
    public List<DeclaredParam> declared() {
        List<DeclaredParam> out = new ArrayList<>();
        declared.forEach((name, d) -> out.add(new DeclaredParam(d.endpointKey(), d.param(), d.replaces(), d.evidence(),
                List.copyOf(declaredRows.getOrDefault(name, List.of())))));
        return out;
    }
    public int rejectedCount()   { return rejected; }

    public int count(String cls) {
        int n = 0;
        for (TestRow r : rows.values()) if (r.cls().equals(cls)) n++;
        return n;
    }

    // ════════════════════════════════════════════════════════════════════════
    // Tools
    // ════════════════════════════════════════════════════════════════════════

    @Tool("取得目前端點所有參數的 Swagger 約束（位置、是否必填、型別、enum、最大最小值、長度、pattern、format、example）。")
    public String getEndpointSpec() {
        return specJson(endpoint);
    }

    /** 一個端點的 Swagger 約束，偵錯 Agent 也會用到。 */
    static String specJson(SwaggerSpec.Endpoint endpoint) {
        ObjectNode out = JSON.createObjectNode();
        out.put("endpoint", endpoint.key);
        out.put("summary", endpoint.summary);
        ArrayNode params = out.putArray("params");
        for (ParamConstraint p : ParamRowValidator.rowParams(endpoint)) {
            ObjectNode n = params.addObject();
            n.put("name", p.name).put("in", p.in).put("required", p.required).put("type", p.type);
            if (!p.enumValues.isEmpty()) n.set("enum", JSON.valueToTree(p.enumValues));
            if (p.minimum != null) n.put("minimum", p.minimum).put("exclusiveMinimum", p.exclusiveMinimum);
            if (p.maximum != null) n.put("maximum", p.maximum).put("exclusiveMaximum", p.exclusiveMaximum);
            if (p.minLength != null) n.put("minLength", p.minLength);
            if (p.maxLength != null) n.put("maxLength", p.maxLength);
            if (p.pattern != null) n.put("pattern", p.pattern);
            if (p.format != null) n.put("format", p.format);
            if (!p.examples.isEmpty()) n.set("examples", JSON.valueToTree(p.examples));
            if (!p.description.isEmpty()) n.put("description", p.description);
        }
        return out.toString();
    }

    @Tool("用程式依等價劃分與邊界值分析找出某個參數的候選值。kind 是 VALID（合法）、INVALID（違反約束）、"
            + "NOT_FOUND_GUESS（符合約束但應該不存在的資源）、EXPECT_REJECT（Swagger 沒寫，依參數規則表預期 API 要拒絕，當 NEG_4XX）。回傳空清單代表程式找不到，可以改用 fetchRealValues，或依語意自己想再用 checkValue 確認。")
    public String findCandidates(@P("參數名稱") String paramName) {
        ParamConstraint p = lookup(paramName);
        if (p == null) return unknownParam(paramName);
        try {
            return JSON.writeValueAsString(ParamCandidateFinder.find(p));
        } catch (Exception e) {
            return "ERROR: " + e.getMessage();
        }
    }

    @Tool("呼叫真實 API 的 GET 端點，取得回應裡出現過的值（例如列表 API 裡真實存在的 id、名稱），"
            + "用來當合法的測試值。只能用沒有路徑參數的 GET 端點；回傳的值還是要自己判斷適不適合。")
    public String fetchRealValues(@P("Swagger 裡的 GET 端點路徑，例如 /resources") String path) {
        return fetchRealValues(spec, path);
    }

    /** 修復 Agent 也會用到，程式碼只有一份。 */
    static String fetchRealValues(SwaggerSpec spec, String path) {
        return Karate.micro.RequestGate.call(() -> fetchRealValuesNow(spec, path));
    }

    private static String fetchRealValuesNow(SwaggerSpec spec, String path) {
        if (spec == null) return "ERROR: 沒有 Swagger";
        String base = spec.serverUrl();
        if (base == null) return "ERROR: Swagger 沒有絕對的 server URL，無法呼叫真實 API";
        SwaggerSpec.Endpoint target = spec.endpoint("GET " + (path == null ? "" : path.trim()));
        if (target == null) return "ERROR: Swagger 沒有 GET " + path + "，可用的端點：" + spec.endpointKeys();
        if (target.path.contains("{")) return "ERROR: 只能呼叫沒有路徑參數的端點";
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + target.path))
                    .timeout(Duration.ofSeconds(10)).GET();
            ApiAuth.applyHeaders(spec, request);
            HttpResponse<String> resp = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300)
                return "ERROR: 真實 API 回傳 " + resp.statusCode();
            String body = resp.body() == null ? "" : resp.body();
            if (body.length() > MAX_BODY_CHARS) body = body.substring(0, MAX_BODY_CHARS);
            return realValuesJson(body);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "ERROR: 被中斷";
        } catch (Exception e) {
            return "ERROR: 無法取得真實值: " + e.getClass().getSimpleName() + " " + e.getMessage();
        }
    }

    @Tool("對目前端點送一個真實請求，回傳狀態碼和回應內容，用來看出 Swagger 沒寫的參數（例如錯誤訊息提到的欄位）。"
            + "DELETE 不能試；改過或建立的資料程式會還原。requestJson：{\"path\":{\"路徑參數\":\"值\"},\"query\":{\"名稱\":\"值\"},\"body\":任何 JSON}，不用的可省略。")
    public String probeRequest(@P("要送的內容") String requestJson) {
        if (++probes > MAX_PROBES) return "ERROR: 這個端點最多試探 " + MAX_PROBES + " 次";
        JsonNode n;
        try {
            n = JSON.readTree(ParamJson.extract(requestJson));
        } catch (Exception e) {
            return "ERROR: requestJson 不是合法的 JSON: " + e.getMessage();
        }
        if (n == null || !n.isObject()) return "ERROR: requestJson 必須是 JSON 物件";
        return ApiProbe.send(spec, endpoint, valuesOf(n.path("path")), valuesOf(n.path("query")),
                n.has("body") ? n.get("body").toString() : null);
    }

    @Tool("找 Swagger 可能沒寫的參數。程式會看三個地方：同一個資源其他端點的參數、列表 API 回應的欄位、空請求的錯誤訊息。"
            + "回傳的只是線索，不代表參數存在：有依據才用 declareParam 提出。")
    public String findParamHints() {
        List<String> known = new ArrayList<>();
        ParamRowValidator.rowParams(endpoint).forEach(p -> known.add(p.name));
        ObjectNode out = JSON.createObjectNode();
        String resource = endpoint.path.replaceAll("/\\{[^/}]+}$", "");

        ArrayNode siblings = out.putArray("otherEndpoints");
        for (SwaggerSpec.Endpoint e : spec.endpoints()) {
            if (e == endpoint || !e.path.startsWith(resource)) continue;
            for (ParamConstraint p : ParamRowValidator.rowParams(e))
                if (!known.contains(p.name) && !"path".equals(p.in)) siblings.add(e.key + " 的 " + p.name + "（" + p.in + "）");
        }

        ArrayNode fields = out.putArray("responseFields");
        if (spec.endpoint("GET " + resource) != null) {
            String body = ApiProbe.getBody(spec, resource);
            if (body != null) {
                try {
                    Set<String> names = new LinkedHashSet<>();
                    fieldNames(JSON.readTree(body), "", names);
                    names.stream().filter(n -> !known.contains(n)).forEach(fields::add);
                } catch (Exception ignored) {
                    // 回應不是 JSON，沒有欄位可以看
                }
            }
        }

        // 空請求的錯誤訊息常常會直接講缺什麼。路徑有參數或 DELETE 就不試
        if (!endpoint.path.contains("{") && !"DELETE".equals(endpoint.method) && ++probes <= MAX_PROBES) {
            boolean hasBody = !"GET".equals(endpoint.method);
            out.put("emptyRequest", ApiProbe.send(spec, endpoint, Map.of(), Map.of(), hasBody ? "{}" : null));
        }
        return out.toString();
    }

    private static void fieldNames(JsonNode n, String prefix, Set<String> out) {
        if (n == null || out.size() >= MAX_HARVEST) return;
        if (n.isArray()) {
            if (!n.isEmpty()) fieldNames(n.get(0), prefix, out);
        } else if (n.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = n.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                if (e.getValue().isValueNode()) out.add(prefix + e.getKey());
                else fieldNames(e.getValue(), prefix + e.getKey() + ".", out);
            }
        }
    }

    @Tool("提出 Swagger 沒寫或寫錯的參數。程式會依等價劃分、邊界值分析（沒有邊界就列舉）回傳它的候選值；"
            + "之後會用真實 API 確認它存在，確認不了就不會進腳本。paramJson：{\"name\":必填,\"in\":\"query|header|body\",\"type\":\"string|integer|number|boolean\","
            + "\"required\":布林,\"minimum\":數字,\"maximum\":數字,\"minLength\":整數,\"maxLength\":整數,\"enum\":[值],\"pattern\":\"\",\"format\":\"\","
            + "\"examples\":[你認為合法的值],\"array\":布林,\"replaces\":\"要取代的 Swagger 參數名稱\",\"evidence\":必填，為什麼認為有這個參數}。"
            + "不知道的欄位就省略，不要編造範圍。")
    public String declareParam(@P("參數的 JSON") String paramJson) {
        JsonNode n;
        try {
            n = JSON.readTree(ParamJson.extract(paramJson));
        } catch (Exception e) {
            return "ERROR: paramJson 不是合法的 JSON: " + e.getMessage();
        }
        if (n == null || !n.isObject()) return "ERROR: paramJson 必須是 JSON 物件";

        String name = n.path("name").asText("").trim();
        String in = n.path("in").asText("").trim();
        String type = n.path("type").asText("string").trim();
        String evidence = n.path("evidence").asText("").trim();
        String replaces = n.hasNonNull("replaces") ? n.get("replaces").asText().trim() : null;
        if ("DELETE".equals(endpoint.method)) return "ERROR: DELETE 不能提出參數，驗證時會真的刪掉資料";
        if (!name.matches("[A-Za-z_][\\w.\\-]*(\\[]\\.[\\w.\\-]+)?")) return "ERROR: 參數名稱不合法：" + name;
        if (!Set.of("query", "header", "body").contains(in)) return "ERROR: in 只能是 query、header、body";
        if ("body".equals(in) && "GET".equals(endpoint.method)) return "ERROR: GET 沒有 body";
        if ("header".equals(in) && name.matches("(?i)authorization|accept|content-type")) return "ERROR: 這個 header 由程式處理";
        if (!DECLARABLE_TYPES.contains(type)) return "ERROR: type 只能是 " + DECLARABLE_TYPES;
        if (evidence.isEmpty()) return "ERROR: 要寫 evidence：為什麼認為有這個參數";
        if (replaces != null && endpoint.param(replaces) == null) return unknownParam(replaces);
        if (!declared.containsKey(name) && declared.size() >= MAX_DECLARED) return "ERROR: 一個端點最多提出 " + MAX_DECLARED + " 個參數";

        ParamConstraint p = new ParamConstraint(name, in, n.path("required").asBoolean(false), type, strings(n.path("enum")),
                number(n.path("minimum")), number(n.path("maximum")), integer(n.path("minLength")), integer(n.path("maxLength")),
                n.hasNonNull("pattern") ? n.get("pattern").asText() : null, n.hasNonNull("format") ? n.get("format").asText() : null,
                false, false, strings(n.path("examples")), evidence, n.path("array").asBoolean(false));
        p.agentDeclared = true;
        declared.put(name, new DeclaredParam(endpoint.key, p, replaces, evidence));
        try {
            return "已記下，HTTP 驗證確認後才會進腳本。程式產生的候選值：" + JSON.writeValueAsString(ParamCandidateFinder.find(p));
        } catch (Exception e) {
            return "已記下，HTTP 驗證確認後才會進腳本。";
        }
    }

    @Tool("檢查一個值是否符合該參數的 Swagger 約束。回傳 VALID，或 INVALID 加上違反的原因。")
    public String checkValue(@P("參數名稱") String paramName, @P("要檢查的值") String value) {
        ParamConstraint p = lookup(paramName);
        if (p == null) return unknownParam(paramName);
        String violation = p.validate(value);
        return violation == null ? "VALID" : "INVALID: " + violation;
    }

    @Tool("把決定好的參數列送進參數表。每一列都會驗證，回傳哪些列被接受、哪些被拒絕和原因；被拒絕的請修正後重送。"
            + "rowsJson 是 JSON 陣列，每個元素：{\"class\":\"POSITIVE|NEG_4XX|NEG_5XX\",\"values\":{\"參數名\":\"值\"},"
            + "\"violated\":\"NEG_4XX 違反什麼\",\"source\":\"swagger|program|real_api|user|llm\"}。"
            + "用 declareParam 提出的參數也可以放進 values，一樣要符合正負向規則，參數確認存在才會留下。"
            + "values 只要寫這一列要測的參數，其他參數程式會補合法的典型值。")
    public String submitRows(@P("參數列的 JSON 陣列") String rowsJson) {
        JsonNode arr;
        try {
            arr = JSON.readTree(ParamJson.extract(rowsJson));
        } catch (Exception e) {
            return "ERROR: rowsJson 不是合法的 JSON: " + e.getMessage();
        }
        if (arr == null || !arr.isArray()) return "ERROR: rowsJson 必須是 JSON 陣列";

        int accepted = 0;
        List<String> problems = new ArrayList<>();
        for (JsonNode n : arr) {
            Map<String, String> values = valuesOf(n.path("values"));
            List<String> usedDeclared = new ArrayList<>(declared.keySet());
            usedDeclared.retainAll(values.keySet());
            if (usedDeclared.size() > 1) {
                rejected++;
                problems.add(n.path("values") + " → 一列只能測一個提出的參數");
                continue;
            }
            String declaredName = usedDeclared.isEmpty() ? null : usedDeclared.get(0);
            ParamRowValidator.Verdict v = declaredName == null
                    ? ParamRowValidator.check(endpoint, n.path("class").asText(null), values, n.path("violated").asText(""),
                            n.path("source").asText(""), allow5xx, hasUserRules)
                    : checkWithDeclared(declared.get(declaredName), n, values);
            if (!v.accepted()) {
                rejected++;
                problems.add(n.path("values") + " → " + v.reason());
                continue;
            }
            String overLimit = overRowLimit(v.row());
            if (overLimit != null) {
                rejected++;
                problems.add(n.path("values") + " → " + overLimit);
                continue;
            }
            if (declaredName != null) {
                List<TestRow> list = declaredRows.computeIfAbsent(declaredName, k -> new ArrayList<>());
                if (list.stream().anyMatch(r -> r.cls().equals(v.row().cls()) && r.values().equals(v.row().values()))) {
                    problems.add(n.path("values") + " → 和已送出的列重複");
                } else {
                    list.add(v.row());
                    accepted++;
                }
                continue;
            }
            String key = v.row().cls() + "|" + v.row().values();
            String overQuota = overQuota(v.row());
            if (overQuota != null) {
                rejected++;
                problems.add(n.path("values") + " → " + overQuota);
                continue;
            }
            if (rows.containsKey(key)) {
                problems.add(n.path("values") + " → 和已送出的列重複");
                continue;
            }
            rows.put(key, v.row());
            accepted++;
        }
        return "接受 " + accepted + " 列。" + (problems.isEmpty() ? "" : "未接受：" + problems + "。") + progress();
    }

    private String progress() {
        int pos = count(TestRow.POSITIVE), neg = count(TestRow.NEG_4XX);
        return "目前 POSITIVE=" + pos + "（目標 " + minPositive + "）、NEG_4XX=" + neg + "（目標 " + minNegative
                + "）、NEG_5XX=" + count(TestRow.NEG_5XX) + "。"
                + (pos >= minPositive && neg >= minNegative ? "已達目標，可以結束。" : "");
    }

    /** 程式直接加入一列（Agent 失敗或列數不足時用）；回傳是否真的加入。 */
    public boolean addFromProgram(String cls, Map<String, String> values, String violated) {
        ParamRowValidator.Verdict v = ParamRowValidator.check(endpoint, cls, values, violated, "program", allow5xx, false);
        if (!v.accepted()) return false;
        return rows.putIfAbsent(v.row().cls() + "|" + new java.util.TreeMap<>(v.row().values()), v.row()) == null;
    }

    // ════════════════════════════════════════════════════════════════════════

    /** 提出的參數走和 Swagger 參數同一個驗證：正向不能違反約束，負向一列只能違反一個參數。 */
    private ParamRowValidator.Verdict checkWithDeclared(DeclaredParam d, JsonNode n, Map<String, String> values) {
        ParamConstraint replaced = endpoint.putParam(d.replaces(), d.param());
        try {
            return ParamRowValidator.check(endpoint, n.path("class").asText(null), values, n.path("violated").asText(""),
                    "agent", allow5xx, hasUserRules);
        } finally {
            endpoint.undoPut(d.param(), replaced);
        }
    }

    /** 規則表每個參數每個類別有列數上限；超過就是同一個等價類在重複。沒有超過回傳 null。 */
    private String overRowLimit(TestRow row) {
        for (Map.Entry<String, String> e : row.values().entrySet()) {
            ParamConstraint p = lookup(e.getKey());
            if (p == null || e.getValue().equals(ParamCandidateFinder.typical(p))) continue;
            int count = 0;
            for (TestRow r : rows.values()) if (r.cls().equals(row.cls()) && e.getValue().equals(r.values().get(p.name))) count = -1;
            if (count < 0) continue;
            String typical = ParamCandidateFinder.typical(p);
            for (TestRow r : rows.values())
                if (r.cls().equals(row.cls()) && r.values().get(p.name) != null && !r.values().get(p.name).equals(typical)) count++;
            for (TestRow r : declaredRows.getOrDefault(p.name, List.of()))
                if (r.cls().equals(row.cls())) count++;
            if (count >= ParamCandidateFinder.MAX_ROWS_PER_PARAM)
                return "參數 " + p.name + " 的 " + row.cls() + " 已經有 " + count + " 列，達到規則表的上限";
        }
        return null;
    }

    /** Agent 有沒有給這個參數、這個類別自己的值。 */
    public boolean agentGave(ParamConstraint p, String cls) {
        return agentExtras.contains(cls + "|" + p.name);
    }

    /** 列數不能因為 Agent 變多：每個參數每個類別，最多多一個程式候選值以外的值。使用者確認的值不受限。 */
    private String overQuota(TestRow row) {
        if ("user".equals(row.source())) return null;
        Set<String> extras = new LinkedHashSet<>();
        for (ParamConstraint p : ParamRowValidator.rowParams(endpoint)) {
            String v = row.values().get(p.name);
            if (v == null || v.equals(ParamCandidateFinder.typical(p))) continue;
            if (ParamCandidateFinder.find(p).stream().anyMatch(c -> c.value().equals(v))) continue;
            String key = row.cls() + "|" + p.name;
            if (agentExtras.contains(key)) return p.name + " 這一類已經有你給的值了，其他等價類別和邊界值由程式產生";
            extras.add(key);
        }
        agentExtras.addAll(extras);
        return null;
    }

    /** Agent 剛提出的參數也查得到，同一套找值和檢查的工具才能用在它身上。 */
    private ParamConstraint lookup(String name) {
        DeclaredParam d = declared.get(name);
        return d != null ? d.param() : endpoint.param(name);
    }

    private static List<String> strings(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node.isArray()) node.forEach(v -> { if (v.isValueNode() && !v.isNull()) out.add(v.asText()); });
        return out;
    }

    private static Double number(JsonNode node) {
        return node.isNumber() ? node.asDouble() : null;
    }

    private static Integer integer(JsonNode node) {
        return node.isNumber() ? node.asInt() : null;
    }

    private String unknownParam(String name) {
        List<String> names = new ArrayList<>();
        ParamRowValidator.rowParams(endpoint).forEach(p -> names.add(p.name));
        return "ERROR: 參數 " + name + " 不在這個端點裡，可用的有 " + names;
    }

    private static Map<String, String> valuesOf(JsonNode node) {
        Map<String, String> values = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> it = node.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            JsonNode v = e.getValue();
            // 物件或陣列的 asText() 是空字串，要保留原始 JSON，交給驗證去拒絕
            values.put(e.getKey(), v.isValueNode() ? (v.isNull() ? "null" : v.asText()) : v.toString());
        }
        return values;
    }

    /** 把回應裡的值收集起來（物件的 key 也算：很多列表 API 用 key 當名稱）。 */
    private static final int MAX_RECORDS = 20;

    /**
     * fetchRealValues 回給 Agent 的內容：
     *   records 回應裡的每一筆資料（只留純量欄位），Agent 才看得出 id 和其他欄位的對應，例如哪個商品庫存夠
     *   values  回應裡出現過的所有值（以前只有這個）
     */
    static String realValuesJson(String body) throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode out = JSON.createObjectNode();
        com.fasterxml.jackson.databind.node.ArrayNode records = out.putArray("records");
        JsonNode list = firstObjectArray(JSON.readTree(body));
        if (list != null) {
            for (JsonNode item : list) {
                if (records.size() >= MAX_RECORDS) break;
                com.fasterxml.jackson.databind.node.ObjectNode r = records.addObject();
                item.fields().forEachRemaining(e -> {
                    if (e.getValue().isValueNode() && e.getValue().asText().length() <= 64) r.set(e.getKey(), e.getValue());
                });
            }
        }
        com.fasterxml.jackson.databind.node.ArrayNode values = out.putArray("values");
        harvestValues(body).forEach(values::add);
        return JSON.writeValueAsString(out);
    }

    /** 回應本身是物件陣列，或物件裡第一個物件陣列欄位（例如 {"items":[...]}）。 */
    private static JsonNode firstObjectArray(JsonNode n) {
        if (n == null) return null;
        if (n.isArray()) return n.size() > 0 && n.get(0).isObject() ? n : null;
        if (!n.isObject()) return null;
        Iterator<Map.Entry<String, JsonNode>> it = n.fields();
        while (it.hasNext()) {
            JsonNode v = it.next().getValue();
            if (v.isArray() && v.size() > 0 && v.get(0).isObject()) return v;
        }
        return null;
    }

    static Set<String> harvestValues(String body) throws Exception {
        Set<String> out = new LinkedHashSet<>();
        walk(JSON.readTree(body), out);
        return out;
    }

    private static void walk(JsonNode n, Set<String> out) {
        if (n == null || out.size() >= MAX_HARVEST) return;
        if (n.isValueNode()) {
            String v = n.asText();
            if (!n.isNull() && !v.isBlank() && v.length() <= 64) out.add(v);
        } else if (n.isArray()) {
            for (JsonNode c : n) walk(c, out);
        } else {
            Iterator<Map.Entry<String, JsonNode>> it = n.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                if (out.size() >= MAX_HARVEST) return;
                out.add(e.getKey());
                walk(e.getValue(), out);
            }
        }
    }
}
