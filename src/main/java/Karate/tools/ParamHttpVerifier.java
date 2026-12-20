package Karate.tools;

import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * B 線的 B5~B8：把參數表的每一列用 HTTP 真的送出去，找到真的能測到參數的組合。
 * 預期來自 Swagger 和參數規則表，不會依 API 的實際回應改變，否則 API 的錯誤就找不到了。
 *
 * 流程（每個端點）：
 *   1. 找到一列真的會成功的「基準列」；找不到時交給修復 Agent，沒有 Agent 時由程式換成真實 API 回傳過的值
 *   2. 其他列只保留要測的那個參數，其餘參數換成基準列的值再送一次
 *      （否則負向列可能是因為別的參數不對才回 4xx，不是真的測到這個參數）
 *   3. 依實際回應處理：
 *        POSITIVE 被拒絕   → 預期不變，記錄 Swagger 和 API 不一致（id 例外：資源不存在是資料狀態，改成負向）
 *        NEG_4XX 回 2xx    → 預期不變，違反 Swagger 的記為 API 缺陷嫌疑，Swagger 沒寫的記為待判斷
 *        任何列回 5xx      → 預期不變，記錄為 API 錯誤
 *
 * 不會改動的情況：401 / 403（缺認證）、429（被限流）、連不上，這些是環境問題，列保留原樣並記錄。
 * DELETE 的正向列不送：送了資源就沒了，後面真實測試那一列反而會失敗。
 * 端點順序是 POST → GET → PUT → PATCH → DELETE，POST 回傳的 id 可以給後面的端點用。
 */
public final class ParamHttpVerifier {

    /** 基準列被拒絕時由修復 Agent 處理；回傳修好的值，修不好回傳 null。 */
    @FunctionalInterface
    public interface BaseRepair {
        Map<String, String> repair(SwaggerSpec.Endpoint endpoint, Map<String, String> start, int status, String response);
    }

    public static final class Report {
        public final ParamTable table = new ParamTable();
        public int sent, confirmed, rewritten, reclassified, unverified;
        public final List<String> apiSuspects = new ArrayList<>();
        public final List<String> apiBugs = new ArrayList<>();
        /** Swagger 說合法，API 卻拒絕 */
        public final List<String> specMismatches = new ArrayList<>();
        /** Swagger 沒寫，規則表預期拒絕，API 卻接受：要由人或 Agent 2 判斷 */
        public final List<String> needsJudgement = new ArrayList<>();
        /** 合法的值回 Swagger 有宣告的 409：和目前的資料狀態衝突，不是 API 的錯 */
        public final List<String> dataState = new ArrayList<>();
        public final List<String> unresolved = new ArrayList<>();
        /** MBCC 第 2 個以後的基準列：「端點 值」 */
        public final List<String> mbccBases = new ArrayList<>();
        /** 符合 Swagger 卻被拒絕的列，交給 Agent 2 判斷原因 */
        public final List<Rejected> rejected = new ArrayList<>();
        /** Agent 和程式提出的列換成基準值之後變成一樣的 */
        public int duplicateRows;
        /** Agent 提出的參數：確認存在的和確認不了的，內容是「端點 參數：原因」 */
        public final List<String> paramsConfirmed = new ArrayList<>();
        public final List<String> paramsUnconfirmed = new ArrayList<>();
        public boolean skipped;
        /** 端點 → 真的被 API 接受的基準列；精簡合併時補值用。找不到基準列的端點不在這裡 */
        public final Map<String, Map<String, String>> bases = new LinkedHashMap<>();
        /** 端點 → 全部確認過的基準列，依順序（第一個就是 bases 裡的那個，MBCC 的其他基準列接在後面）；分等級時用 */
        public final Map<String, List<Map<String, String>>> allBases = new LinkedHashMap<>();
        /** 基準列的成功回應是快取給的（有 Age 標頭），查詢參數沒有真的被檢查過：這些端點的基準列算沒確認 */
        public final Set<String> cachedBases = new LinkedHashSet<>();
        /** 找到的參數依賴和驗證結果（寫進指標檔） */
        public final List<Map<String, Object>> dependencies = new ArrayList<>();
        /** 其他種類依賴的候選（Requires 等），這一版不產生測試列 */
        public final List<String> dependencyCandidates = new ArrayList<>();
    }

    /** 依賴驗證的結果 */
    public static final String DEP_CONFIRMED = "已確認";
    public static final String DEP_SUSPECT = "規格有寫但 API 沒擋";
    public static final String DEP_UNCONFIRMED = "未證實";
    public static final String DEP_NOT_CHECKED = "沒有驗證";

    /** 符合 Swagger 卻被拒絕的一列。 */
    public record Rejected(String endpointKey, Map<String, String> values, String param, int status, String response) {}

    /** @param cached 回應有 Age 標頭而且大於 0：是快取給的，API 這次可能沒有真的檢查參數 */
    private record Resp(int status, String body, boolean cached) {
        Resp(int status, String body) { this(status, body, false); }
        boolean ok()      { return status >= 200 && status < 300; }
        boolean client()  { return status >= 400 && status < 500; }
        boolean server()  { return status >= 500; }
        boolean envIssue() { return status == 401 || status == 403 || status == 407 || status == 429 || status < 0; }
    }

    private static final List<String> METHOD_ORDER = List.of("POST", "GET", "PUT", "PATCH", "DELETE");
    private static final int MAX_HARVEST_PER_KEY = 20;
    private static final int MAX_BASE_TRIES = 8;
    private static final int MAX_BODY_FOR_PROMPT = 400;
    private static final long TIME_BUDGET_MS = 150_000;
    public static final long MAX_TIME_BUDGET_MS = 900_000;
    /** 每列平均要送的請求和回應時間，列數多的 API 才驗證得完 */
    private static final long TIME_PER_ROW_MS = 2_000;
    private static final long REQUEST_DELAY_MS = 30;
    private static final String ANY_KEY = "*";
    private static final int MAX_ENUMERATION_TRIES = 10;
    /** 正向 DELETE 要刪幾筆：專門建立的資料，不動 API 原本的資料 */
    private static final int DELETE_FIXTURES = 2;
    private static final int CONFIRM_BASE_TRIES = 3;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final SwaggerSpec spec;
    private final String baseUrl;
    private BaseRepair baseRepair;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Map<String, Set<String>> harvest = new HashMap<>();
    /** 依資源分開的真實值：商品的 id 不能拿去當購物車的 id。「/a|欄位」→ 值 */
    private final Map<String, Set<String>> harvestByResource = new HashMap<>();
    /** 取得值的端點，collect 時用來分資源 */
    private String collectingFrom;
    private SwaggerSpec.Endpoint currentEndpoint;
    /** POST 確認會成功的參數，用來建立給 DELETE 刪的資料 */
    private final Map<String, Map<String, String>> postBases = new HashMap<>();
    private Report report;
    /** 最近一次成功（2xx）的回應是不是快取給的 */
    private boolean lastOkCached;
    private long deadline;
    /** 還留著的、測試建立的資源：POST 端點 → {DELETE 的網址, id} */
    private final Map<String, String[]> liveCreated = new LinkedHashMap<>();
    private final Set<String> cannotRestore = new LinkedHashSet<>();
    /** PUT 改過的資源的原始內容：網址 → 回應內容 */
    private final Map<String, String> originals = new LinkedHashMap<>();
    /** 組合列拆開時，「基準列＋一個值」單獨送的結果；同一個值在好幾列被拒絕時不重複送 */
    private final Map<String, Resp> singleResults = new HashMap<>();
    /**
     * 組合階段測到、而且留在腳本裡的值（端點 參數=值）：在被接受的組合列裡，或單獨重送被拒絕、記成找到的問題。
     * 排好的組合列送出前可能被改掉（依賴換回基準值、重複、時間到），被拒絕的列裡的其他值也被遮住了，這些都不算測到。
     */
    private final Set<String> comboTested = new HashSet<>();
    /** 參數間的大小關係：① 說明文字、② 命名規則，加上 Agent 提出的 ③ */
    private List<ParamDependencies.Dependency> dependencies = List.of();
    private final List<ParamDependencies.Dependency> agentDependencies = new ArrayList<>();

    /** 正向列的組合方式；BCC 是預設，PAIRWISE、ALL 是對照組 */
    private Combinations.Mode combination = Combinations.Mode.BCC;

    public void setCombination(Combinations.Mode mode) {
        this.combination = mode == null ? Combinations.Mode.BCC : mode;
    }

    /** MBCC 的基準列數（含第一個）；BCC 是 1 */
    private int mbccBases = 2;

    public void setMbccBases(int n) {
        this.mbccBases = Math.max(1, n);
    }

    /** false：不找參數依賴（實驗的「只有 BCC」組），沒有依賴列，也不調整違反依賴的列 */
    private boolean dependenciesEnabled = true;

    public void setDependenciesEnabled(boolean enabled) {
        this.dependenciesEnabled = enabled;
    }

    /** Agent 提出、已經檢查過欄位和型別的依賴（③）；verify 之前設定。 */
    public void setAgentDependencies(List<ParamDependencies.Dependency> deps) {
        agentDependencies.clear();
        if (deps != null) agentDependencies.addAll(deps);
    }

    /** 這次驗證用到的依賴（① ② ③）。 */
    public List<ParamDependencies.Dependency> dependencies() {
        return List.copyOf(dependencies);
    }

    private static boolean samePair(ParamDependencies.Dependency a, ParamDependencies.Dependency b) {
        return a.endpointKey().equals(b.endpointKey())
                && (a.low().equals(b.low()) && a.high().equals(b.high()) || a.low().equals(b.high()) && a.high().equals(b.low()));
    }

    public ParamHttpVerifier(SwaggerSpec spec, String baseUrl) {
        this.spec = spec;
        this.baseUrl = baseUrl == null ? null : baseUrl.replaceAll("/+$", "");
    }

    /** 微服務：參照的資料在別的服務，那邊現在真的存在的值（服務相依圖）；單一服務時是空的。 */
    private List<Karate.micro.RelatedValues.Source> related = List.of();

    public void setRelated(List<Karate.micro.RelatedValues.Source> related) {
        this.related = related == null ? List.of() : List.copyOf(related);
    }

    /** 微服務平行產生時，整批驗證排隊送（見 {@link Karate.micro.RequestGate}）。 */
    public Report verify(ParamTable input) {
        return Karate.micro.RequestGate.call(() -> verifyNow(input));
    }

    private Report verifyNow(ParamTable input) {
        report = new Report();
        singleResults.clear();
        comboTested.clear();
        if (baseUrl == null || !baseUrl.matches("(?i)^https?://.+")) {
            report.skipped = true;
            report.unresolved.add("Swagger 沒有絕對的 server URL，參數沒有用 HTTP 驗證");
            report.table.addAll(input.rows());
            input.declared().forEach(d -> report.paramsUnconfirmed.add(d.endpointKey() + " " + d.param().name + "：沒有 HTTP 驗證，無法確認"));
            return report;
        }
        deadline = System.currentTimeMillis()
                + Math.max(TIME_BUDGET_MS, Math.min(MAX_TIME_BUDGET_MS, input.size() * TIME_PER_ROW_MS));
        dependencies = dependenciesEnabled ? new ArrayList<>(ParamDependencies.find(spec)) : new ArrayList<>();
        if (dependenciesEnabled)
            for (ParamDependencies.Dependency d : agentDependencies)
                if (dependencies.stream().noneMatch(k -> samePair(k, d))) dependencies.add(d);
        if (dependenciesEnabled) for (SwaggerSpec.Endpoint ep : spec.endpoints()) report.dependencyCandidates.addAll(ParamDependencies.requiresCandidates(ep));
        harvestFromListEndpoints();

        Set<String> keys = new LinkedHashSet<>(input.endpointKeys());
        input.declared().forEach(d -> keys.add(d.endpointKey()));
        List<String> endpoints = new ArrayList<>(keys);
        endpoints.sort(Comparator.comparingInt(k -> {
            int i = METHOD_ORDER.indexOf(k.substring(0, k.indexOf(' ')));
            return i < 0 ? METHOD_ORDER.size() : i;
        }));

        for (String key : endpoints) {
            List<TestRow> rows = new ArrayList<>();
            for (TestRow r : input.rows()) if (r.endpointKey().equals(key)) rows.add(r);

            SwaggerSpec.Endpoint ep = spec.endpoint(key);
            currentEndpoint = ep;
            if (ep == null || outOfTime()) {
                keepUnverified(rows);
                input.declared().stream().filter(d -> d.endpointKey().equals(key))
                        .forEach(d -> report.paramsUnconfirmed.add(key + " " + d.param().name + "：時間不夠，沒有確認"));
                continue;
            }
            rows = confirmDeclared(ep, rows, input.declared().stream().filter(d -> d.endpointKey().equals(key)).toList());
            if ("DELETE".equals(ep.method)) verifyDelete(ep, rows);
            else verifyEndpoint(ep, rows);
            // 負向列送出前會刪掉上一筆，最後可能什麼都沒留下：補建一筆給後面的端點，API 有其他資料時下面會刪掉
            if (postBases.containsKey(key) && !liveCreated.containsKey(key)) send(ep, postBases.get(key));
            // 這個 POST 驗證完就清掉，後面的端點才不會把它當成真實存在的 id
            releaseCreated(key);
        }
        reportKeptData();
        report.duplicateRows = report.table.removeDuplicates();
        return report;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 一個端點
    // ════════════════════════════════════════════════════════════════════════

    /**
     * Agent 提出的參數要有真實 API 的證據才算存在：API 通常會忽略不認識的參數，只回 200 不能當證據。
     * 證據是：少了它會被拒絕、加上就成功；合法值接受但違規值被拒絕；GET 的回應內容跟著改變。
     * 確認後測試值由 ParamCandidateFinder 依同一套規則產生，之後和其他列一樣驗證。
     */
    private List<TestRow> confirmDeclared(SwaggerSpec.Endpoint ep, List<TestRow> rows, List<DeclaredParam> todo) {
        if (todo.isEmpty()) return rows;
        Map<DeclaredParam, ParamConstraint> replaced = new LinkedHashMap<>();
        for (DeclaredParam d : todo) replaced.put(d, ep.putParam(d.replaces(), d.param()));

        Map<String, String> base = null;
        Map<String, String> start = new LinkedHashMap<>();
        List<TestRow> positive = byClass(rows, TestRow.POSITIVE);
        for (int i = 0; i < Math.max(1, Math.min(positive.size(), CONFIRM_BASE_TRIES)) && base == null; i++) {
            start = withoutDeclared(ep, i < positive.size() ? positive.get(i).values() : Map.of(), replaced);
            Resp plain = send(ep, start);
            if (plain.ok()) base = start;
        }

        Map<DeclaredParam, String> proven = new LinkedHashMap<>();
        Set<DeclaredParam> required = new LinkedHashSet<>();
        if (base == null) {
            // 現有的參數都不成功：可能是少了必填參數，全部加上再一個一個拿掉
            Map<String, String> all = new LinkedHashMap<>(start);
            for (DeclaredParam d : todo) {
                String v = ParamCandidateFinder.typical(d.param());
                if (v != null) all.put(d.param().name, v);
            }
            if (send(ep, all).ok()) {
                base = new LinkedHashMap<>(all);
                for (DeclaredParam d : todo) {
                    Map<String, String> without = new LinkedHashMap<>(all);
                    without.remove(d.param().name);
                    Resp r = send(ep, without);
                    if (r.client()) {
                        proven.put(d, "少了它 API 回 " + r.status + "，加上就成功");
                        required.add(d);
                    } else {
                        base.remove(d.param().name);
                    }
                }
            }
        }

        for (DeclaredParam d : todo) {
            ParamConstraint p = d.param();
            String why = proven.get(d);
            if (why == null && base != null && !outOfTime()) why = provesOptional(ep, p, base);
            if (why == null) {
                ep.undoPut(p, replaced.get(d));
                report.paramsUnconfirmed.add(ep.key + " " + p.name + (replaced.get(d) != null && d.replaces() == null
                        ? "：Swagger 已有這個參數，提出的約束沒有證據，維持 Swagger 的寫法"
                        : "：真實 API 沒有證據顯示這個參數存在"));
                continue;
            }
            ParamConstraint confirmed = required.contains(d) ? p.withRequired(true) : p;
            ep.putParam(p.name, confirmed);
            ParamConstraint old = replaced.get(d);
            report.table.confirm(new DeclaredParam(ep.key, confirmed, old == null ? null : old.name, why));
            report.paramsConfirmed.add(ep.key + " " + p.name + "：" + why);
            rows = rowsWithParam(ep, rows, confirmed, old == null ? null : old.name, d.agentRows());
        }
        return rows;
    }

    /** @return 選填參數存在的證據；沒有是 null */
    private String provesOptional(SwaggerSpec.Endpoint ep, ParamConstraint p, Map<String, String> base) {
        String good = ParamCandidateFinder.typical(p);
        if (good == null) return null;
        Map<String, String> with = new LinkedHashMap<>(base);
        with.put(p.name, good);
        Resp accepted = send(ep, with);
        if (!accepted.ok()) return null;

        for (ParamCandidateFinder.Candidate c : ParamCandidateFinder.forClass(p, TestRow.NEG_4XX)) {
            if (c.kind() != ParamCandidateFinder.Kind.INVALID || SpecialValues.isToken(c.value())) continue;
            with.put(p.name, c.value());
            Resp bad = send(ep, with);
            if (bad.client() || bad.server())
                return "合法值 " + good + " 接受，違規值 " + c.value() + " 回 " + bad.status;
            break;
        }
        if (!"GET".equals(ep.method)) return null;
        // 先確認沒帶參數時回應是穩定的，內容不同才能算是這個參數造成的
        String first = send(ep, base).body(), second = send(ep, base).body();
        if (first != null && first.equals(second) && !first.equals(accepted.body()))
            return "帶了合法值 " + good + " 之後回應內容改變";
        return null;
    }

    private Map<String, String> withoutDeclared(SwaggerSpec.Endpoint ep, Map<String, String> values,
                                                Map<DeclaredParam, ParamConstraint> replaced) {
        Map<String, String> out = new LinkedHashMap<>(values);
        replaced.forEach((d, old) -> {
            out.remove(d.param().name);
            if (old != null) out.remove(old.name);
        });
        for (ParamConstraint p : ParamRowValidator.rowParams(ep)) {
            if (!"path".equals(p.in) || out.containsKey(p.name)) continue;
            List<String> real = namedValues(p);
            if (!real.isEmpty()) out.put(p.name, real.get(0));
        }
        return out;
    }

    /** 確認的參數放進現有的列（用典型值），再加上它自己的等價類別和邊界值。 */
    private List<TestRow> rowsWithParam(SwaggerSpec.Endpoint ep, List<TestRow> rows, ParamConstraint p, String replacedName, List<TestRow> agentRows) {
        String typical = ParamCandidateFinder.typical(p);
        List<TestRow> out = new ArrayList<>();
        for (TestRow r : rows) {
            // 測舊參數的列已經沒有意義
            if (replacedName != null && r.violated().startsWith(replacedName + ":")) continue;
            Map<String, String> values = new LinkedHashMap<>(r.values());
            if (replacedName != null) values.remove(replacedName);
            if (values.containsKey(SpecialValues.BODY)) values.put(SpecialValues.BODY, bodyWithParam(values.get(SpecialValues.BODY), p, typical, replacedName));
            else values.put(p.name, typical);
            out.add(new TestRow(r.endpointKey(), r.cls(), values, r.violated(), r.source(), r.confirmed()));
        }
        for (String cls : List.of(TestRow.POSITIVE, TestRow.NEG_4XX)) {
            int added = 0;
            for (ParamCandidateFinder.Candidate c : ParamCandidateFinder.forClass(p, cls)) {
                if (added >= ParamCandidateFinder.MAX_ROWS_PER_PARAM) break;
                Map<String, String> values = new LinkedHashMap<>();
                values.put(p.name, c.value());
                String why = c.kind() == ParamCandidateFinder.Kind.EXPECT_REJECT ? p.name + ": " + ParamCandidateFinder.TO_JUDGE + "，" + c.partition() : c.partition();
                ParamRowValidator.Verdict v = ParamRowValidator.check(ep, cls, values, why, "agent", false, false);
                if (v.accepted()) {
                    out.add(v.row());
                    added++;
                }
            }
        }
        // Agent 自己想的值：確認後的約束可能更準（例如必填），要再過一次正負向規則
        for (TestRow r : agentRows) {
            ParamRowValidator.Verdict v = ParamRowValidator.check(ep, r.cls(), r.values(), r.violated(), "agent", false, false);
            if (!v.accepted()) {
                report.unresolved.add(ep.key + " " + p.name + "：Agent 的列不符合正負向規則，沒有採用（" + v.reason() + "）");
            } else if (out.stream().noneMatch(x -> x.cls().equals(v.row().cls()) && x.values().equals(v.row().values()))) {
                out.add(v.row());
            }
        }
        return out;
    }

    /** 整段 body 的列也要帶上新的參數，否則是因為少了它被拒絕，測不到原本要測的形狀。 */
    private static String bodyWithParam(String raw, ParamConstraint p, String typical, String replacedName) {
        if (!"body".equals(p.in) || p.name.contains(".") || typical == null) return raw;
        try {
            JsonNode n = JSON.readTree(raw);
            if (n == null || !n.isObject()) return raw;
            com.fasterxml.jackson.databind.node.ObjectNode o = (com.fasterxml.jackson.databind.node.ObjectNode) n;
            if (replacedName != null) o.remove(replacedName);
            JsonNode value = ("integer".equals(p.type) || "number".equals(p.type) || "boolean".equals(p.type)) ? JSON.readTree(typical) : o.textNode(typical);
            if (p.array) o.putArray(p.name).add(value);
            else o.set(p.name, value);
            return o.toString();
        } catch (Exception e) {
            return raw;
        }
    }

    private void verifyEndpoint(SwaggerSpec.Endpoint ep, List<TestRow> rows) {
        // 有依賴的欄位：基準列要符合關係，換一個值的列也不能順便違反關係
        rows = rows.stream().map(r -> withRelations(ep, r)).toList();
        // 調整過還是違反依賴的正向列是不可能成立的組合，不送
        rows = rows.stream().filter(r -> {
            ParamDependencies.Dependency d = TestRow.POSITIVE.equals(r.cls()) ? ParamDependencies.violated(ep, dependencies, r.values()) : null;
            if (d != null) report.unresolved.add(ep.key + " " + r.values() + "：和依賴 " + d.text() + " 不能同時成立，這一列沒有送");
            return d == null;
        }).toList();
        List<TestRow> positive = byClass(rows, TestRow.POSITIVE);
        List<TestRow> negative = byClass(rows, TestRow.NEG_4XX);
        List<TestRow> toJudge = byClass(rows, TestRow.JUDGE);
        List<TestRow> others = new ArrayList<>(rows);
        others.removeAll(positive);
        others.removeAll(negative);
        others.removeAll(toJudge);
        report.table.addAll(others);

        // 1. 基準列
        Map<String, String> base = null;
        Resp last = null;
        for (TestRow r : positive) {
            last = send(ep, r.values());
            if (last.status == 401 || last.status == 403 || last.status == 407) {
                report.unresolved.add(ep.key + "：需要認證（" + last.status + "），這個端點的參數沒有驗證");
                keepUnverified(rows.stream().filter(x -> !others.contains(x)).toList());
                return;
            }
            if (last.ok()) {
                base = new LinkedHashMap<>(r.values());
                break;
            }
        }
        if (base == null && !positive.isEmpty()) {
            // 程式先修（換真實值、改下邊界），修不了才交給 Agent；和 A 線、合併後的順序一樣
            Map<String, String> start = positive.get(0).values();
            base = repairBase(ep, start, last);
            if (base == null && baseRepair != null)
                base = baseRepair.repair(ep, start, last == null ? -1 : last.status, last == null ? null : last.body);
            if (base == null) {
                report.unresolved.add(ep.key + "：找不到會成功的參數組合，參數值沒有確認"
                        + (last == null ? "" : "（最後回應 " + last.status + "）"));
            } else {
                report.table.add(new TestRow(ep.key, TestRow.POSITIVE, base, "", "observed", false));
                report.confirmed++;
            }
        }

        if (base != null && "POST".equals(ep.method)) postBases.put(ep.key, base);
        if (base != null) {
            report.bases.put(ep.key, new LinkedHashMap<>(base));
            report.allBases.put(ep.key, new ArrayList<>(List.of(new LinkedHashMap<>(base))));
            if (lastOkCached && hasQuery(ep, base)) {
                report.cachedBases.add(ep.key);
                report.unresolved.add(ep.key + "：基準列的成功回應是快取給的（Age 標頭），查詢參數不算確認，這個端點的案例分級時當成基準列未確認");
            }
        }

        // 整段 body 的列是物件規則用典型值組的；換成基準列的值，才是因為形狀被拒絕，不是因為 id 不存在
        if (base != null) {
            final Map<String, String> known = base;
            positive = positive.stream().map(r -> shapeWithBase(ep, r, known)).toList();
            negative = negative.stream().map(r -> shapeWithBase(ep, r, known)).toList();
        }

        // 2. 正向列：預設 BCC 一次只換一個值；對照組兩兩組合（Pairwise）、全部組合（超過上限的端點用 BCC）
        Set<Map<String, String>> done = new LinkedHashSet<>();
        List<Map<String, String>> combos = base == null ? null : Combinations.positive(ep, base, combination);
        if (combos != null) {
            for (TestRow r : positive) if (r.values().equals(base)) verifyPositive(ep, r, base, done);
            for (Map<String, String> c : combos) verifyCombination(ep, c, base);
            // 組合只用規則找到的合法值；參數表裡組合沒涵蓋的正向列（Agent 想的值、路徑參數、宣告的參數）照 BCC 送，
            // 每個值至少測一次，不會因為改用組合就少測
            for (TestRow r : positive)
                if (!r.values().equals(base) && !covered(ep, r.values(), base)) verifyPositive(ep, r, base, done);
        } else {
            if (combination != Combinations.Mode.BCC && combination != Combinations.Mode.MBCC && base != null)
                report.unresolved.add(ep.key + "：全部組合超過 " + Combinations.MAX_ALL + " 組，這個端點用 BCC");
            for (TestRow r : positive) {
                if (base == null) {
                    keepUnverified(List.of(r));
                } else {
                    verifyPositive(ep, r, base, done);
                }
            }
        }

        if (base != null) addRealNormals(ep, base);

        // 3. 負向列
        Set<String> confirmedNeg = new LinkedHashSet<>();
        for (TestRow r : negative) verifyNegative(ep, r, base, confirmedNeg);
        for (TestRow r : toJudge) verifyToJudge(ep, r, base);

        // 4. 沒有邊界的參數：用真實值列舉
        if (base != null) enumerateRealValues(ep, base);

        // 5. 參數之間的依賴：A=B、A 比 B 大一格
        verifyDependencies(ep, base);

        // 6. MBCC：其他基準列也各自一次換一個值，正向列和負向列都套（MBCC：Offutt & Alluri 2014）
        if (combination == Combinations.Mode.MBCC && base != null) moreBases(ep, base, positive, negative, done, confirmedNeg);
    }

    /**
     * MBCC 的第 2 個以後的基準列：每個參數換成還沒當過基準值的另一個合法值，送真實請求確認會成功；
     * 全部一起換被拒絕，就一個一個換，被拒絕的參數維持第一個基準列的值。
     * 再把參數表的每一列改成以這個基準列為底（只保留那一列和第一個基準列不同的值）重新驗證。
     */
    private void moreBases(SwaggerSpec.Endpoint ep, Map<String, String> first, List<TestRow> positive, List<TestRow> negative,
                           Set<Map<String, String>> done, Set<String> confirmedNeg) {
        List<Map<String, String>> bases = new ArrayList<>(List.of(first));
        while (bases.size() < mbccBases && !outOfTime()) {
            Map<String, String> other = otherBase(ep, bases);
            if (other == null) {
                report.unresolved.add(ep.key + "：找不到第 " + (bases.size() + 1) + " 個會成功的基準列，MBCC 只用 " + bases.size() + " 個");
                return;
            }
            bases.add(other);
            report.mbccBases.add(ep.key + " " + other);
            report.allBases.computeIfAbsent(ep.key, k -> new ArrayList<>(List.of(new LinkedHashMap<>(first)))).add(new LinkedHashMap<>(other));
            if (!hasRow(ep.key, TestRow.POSITIVE, other)) {
                report.table.add(new TestRow(ep.key, TestRow.POSITIVE, other, "", MBCC, false));
                report.confirmed++;
            }
            for (TestRow r : positive) {
                if (outOfTime()) return;
                Map<String, String> v = new LinkedHashMap<>(other);
                r.values().forEach((k, val) -> { if (!val.equals(first.get(k))) v.put(k, val); });
                Map<String, String> adjusted = relations(ep, v, null);
                if (adjusted.equals(other) || ParamDependencies.violated(ep, dependencies, adjusted) != null
                        || hasRow(ep.key, TestRow.POSITIVE, adjusted)) continue;
                verifyPositive(ep, new TestRow(ep.key, TestRow.POSITIVE, adjusted, "", MBCC, false), other, done);
            }
            for (TestRow r : negative) {
                if (outOfTime()) return;
                String focus = violatedParam(ep, r);
                if (focus == null) continue;   // 整段 body 這類沒有單一參數的列，第一個基準列測過就夠了
                Map<String, String> v = new LinkedHashMap<>(other);
                v.put(focus, r.values().get(focus));
                if (hasRow(ep.key, TestRow.NEG_4XX, relations(ep, v, focus))) continue;
                verifyNegative(ep, new TestRow(ep.key, TestRow.NEG_4XX, r.values(), r.violated(), MBCC, false), other, confirmedNeg);
            }
        }
    }

    /** 成功、而且不是快取給的；有查詢參數的請求拿到快取的 2xx，不能證明這些參數被接受（快取常常不看查詢參數） */
    private static boolean freshOk(SwaggerSpec.Endpoint ep, Resp r, Map<String, String> values) {
        return r.ok() && !(r.cached() && hasQuery(ep, values));
    }

    private static boolean hasQuery(SwaggerSpec.Endpoint ep, Map<String, String> values) {
        for (ParamConstraint p : ParamRowValidator.rowParams(ep))
            if ("query".equals(p.in) && values.containsKey(p.name) && !SpecialValues.MISSING.equals(values.get(p.name))) return true;
        return false;
    }

    /** MBCC 產生的列的來源 */
    public static final String MBCC = "mbcc";

    /** @return 和現有基準列都不同、而且真實 API 接受的基準列；找不到是 null */
    private Map<String, String> otherBase(SwaggerSpec.Endpoint ep, List<Map<String, String>> bases) {
        Map<String, String> first = bases.get(0);
        Map<String, String> alternatives = new LinkedHashMap<>();
        for (ParamConstraint p : ParamRowValidator.rowParams(ep)) {
            if (!first.containsKey(p.name)) continue;   // 第一個基準列沒帶的選填參數，維持不帶
            Set<String> used = new HashSet<>();
            for (Map<String, String> b : bases) if (b.get(p.name) != null) used.add(b.get(p.name));
            List<String> values = new ArrayList<>();
            if ("path".equals(p.in) || ParamCandidateFinder.isId(p)) values.addAll(namedValues(p));   // 真實存在的值優先
            for (ParamCandidateFinder.Candidate c : ParamCandidateFinder.forClass(p, TestRow.POSITIVE)) values.add(c.value());
            for (String v : values)
                if (!SpecialValues.isToken(v) && !used.contains(v) && p.validate(v) == null) { alternatives.put(p.name, v); break; }
        }
        if (alternatives.isEmpty()) return null;

        Map<String, String> all = new LinkedHashMap<>(first);
        all.putAll(alternatives);
        all = relations(ep, all, null);
        if (ParamDependencies.violated(ep, dependencies, all) == null && !bases.contains(all) && freshOk(ep, send(ep, all), all)) return all;

        Map<String, String> current = new LinkedHashMap<>(first);
        for (Map.Entry<String, String> e : alternatives.entrySet()) {
            if (outOfTime()) break;
            Map<String, String> candidate = new LinkedHashMap<>(current);
            candidate.put(e.getKey(), e.getValue());
            candidate = relations(ep, candidate, e.getKey());
            if (ParamDependencies.violated(ep, dependencies, candidate) != null) continue;
            if (freshOk(ep, send(ep, candidate), candidate)) current = new LinkedHashMap<>(candidate);
        }
        return bases.contains(current) ? null : current;
    }

    /** 這一列和基準列不同的每個值，組合階段都真的測到了（{@link #comboTested}） */
    private boolean covered(SwaggerSpec.Endpoint ep, Map<String, String> values, Map<String, String> base) {
        for (Map.Entry<String, String> e : values.entrySet()) {
            if (e.getValue().equals(base.get(e.getKey()))) continue;
            if (!comboTested.contains(testedKey(ep, e.getKey(), e.getValue()))) return false;
        }
        return true;
    }

    /** 這一列和基準列不同的值都記成測到了 */
    private void markTested(SwaggerSpec.Endpoint ep, Map<String, String> values, Map<String, String> base) {
        values.forEach((k, v) -> {
            if (!v.equals(base.get(k))) comboTested.add(testedKey(ep, k, v));
        });
    }

    private static String testedKey(SwaggerSpec.Endpoint ep, String param, String value) {
        return ep.key + " " + param + "=" + value;
    }

    /** 組合的一列：違反依賴就調整，還是不能成立就不送；被拒絕就拆開找原因（{@link #splitCombination}）。 */
    private void verifyCombination(SwaggerSpec.Endpoint ep, Map<String, String> values, Map<String, String> base) {
        Map<String, String> v = relations(ep, values, null);
        // 調整後還是不能成立：這組依賴的兩個欄位換回基準值，同一列的其他組合還能測到（Cohen, Dwyer & Shi 2008 的限制處理）
        for (int guard = 0; guard < 4; guard++) {
            ParamDependencies.Dependency d = ParamDependencies.violated(ep, dependencies, v);
            if (d == null) break;
            v = new LinkedHashMap<>(v);
            v.put(d.low(), base.get(d.low()));
            v.put(d.high(), base.get(d.high()));
            v = relations(ep, v, null);
        }
        if (ParamDependencies.violated(ep, dependencies, v) != null || hasRow(ep.key, TestRow.POSITIVE, v) || outOfTime()) return;
        String source = combination.name().toLowerCase();
        Resp resp = send(ep, v);
        if (resp.envIssue()) {
            keepUnverified(List.of(new TestRow(ep.key, TestRow.POSITIVE, v, "", source, false)));
        } else if (resp.ok()) {
            report.table.add(new TestRow(ep.key, TestRow.POSITIVE, v, "", source, false));
            report.confirmed++;
            markTested(ep, v, base);
        } else {
            splitCombination(ep, v, base, source, resp);
        }
    }

    /**
     * 組合列被拒絕：一次只留一個和基準列不同的值重送（和 BCC 的 {@link #verifyPositive} 一樣），找出是哪個值被拒絕。
     *   有值單獨也被拒絕 → 那個值記成找到的問題；這一列把那些值換回基準值再送一次，同一列的其他組合才不會白測
     *   每個值單獨都成功 → 是值的組合被拒絕，整列留下當找到的問題
     * 同一個值在好幾列被拒絕時，單獨重送的結果記在 {@link #singleResults}，不重複送。換回基準值的那一列只送一次，不再往下拆。
     */
    private void splitCombination(SwaggerSpec.Endpoint ep, Map<String, String> v, Map<String, String> base, String source, Resp resp) {
        List<String> changed = new ArrayList<>();
        List<String> culprits = new ArrayList<>();
        Set<String> handled = new HashSet<>();     // 已經單獨試過，或單獨不可能成立
        boolean incomplete = false;
        for (Map.Entry<String, String> e : v.entrySet()) {
            if (e.getValue().equals(base.get(e.getKey()))) continue;
            changed.add(e.getKey());
            Map<String, String> single = new LinkedHashMap<>(base);
            single.put(e.getKey(), e.getValue());
            single = new LinkedHashMap<>(relations(ep, single, e.getKey()));
            if (ParamDependencies.violated(ep, dependencies, single) != null) {   // 單獨不可能成立，不是它
                handled.add(e.getKey());
                continue;
            }
            String key = ep.key + " " + single;
            Resp r = single.equals(v) ? resp : singleResults.get(key);
            if (r == null) {
                if (outOfTime()) {
                    incomplete = true;
                    break;
                }
                r = send(ep, single);
                singleResults.put(key, r);
                if (!r.envIssue() && !r.ok()) keepPositive(ep, single, e.getKey(), source, r);
            } else if (single.equals(v) && !r.envIssue() && !r.ok()) {
                keepPositive(ep, single, e.getKey(), source, r);
            }
            if (r.envIssue()) {
                keepUnverified(List.of(new TestRow(ep.key, TestRow.POSITIVE, v, "", source, false)));
                return;
            }
            handled.add(e.getKey());
            // 單獨被拒絕的列有留在腳本裡（keepPositive），才算測到；單獨成功的沒有留下，後面照 BCC 補送才會進腳本
            if (!r.ok()) {
                markTested(ep, single, base);
                culprits.add(e.getKey());
            }
        }
        if (culprits.isEmpty()) {
            // 每個值單獨都成功（或沒辦法單獨送）：是組合被拒絕；時間到沒拆完的也整列留下
            keepPositive(ep, v, "(組合" + (incomplete ? "，沒拆完" : "") + "：" + String.join("、", changed) + ")", source, resp);
            return;
        }
        if (incomplete) {
            // 已經找到被拒絕的值，但還有值沒試：不能當成那些值沒問題，要記下來（沒試的值沒記成測到，後面會照 BCC 補送）
            List<String> untried = new ArrayList<>();
            v.forEach((k, val) -> {
                if (!val.equals(base.get(k)) && !handled.contains(k)) untried.add(k + "=" + val);
            });
            report.unresolved.add(ep.key + " " + v + "：時間到，組合列沒拆完（被拒絕的值：" + String.join("、", culprits)
                    + "；還沒試：" + String.join("、", untried) + "）");
            return;
        }
        if (culprits.size() == changed.size()) return;    // 每個值都是單獨被拒絕，已經各自記下

        Map<String, String> retry = new LinkedHashMap<>(v);
        for (String c : culprits) retry.put(c, base.get(c));
        retry = relations(ep, retry, null);
        if (retry.equals(base) || ParamDependencies.violated(ep, dependencies, retry) != null
                || hasRow(ep.key, TestRow.POSITIVE, retry) || outOfTime()) return;
        Resp again = send(ep, retry);
        if (again.envIssue()) {
            keepUnverified(List.of(new TestRow(ep.key, TestRow.POSITIVE, retry, "", source, false)));
        } else if (again.ok()) {
            report.table.add(new TestRow(ep.key, TestRow.POSITIVE, retry, "", source, false));
            report.rewritten++;
            markTested(ep, retry, base);
        } else {
            List<String> rest = new ArrayList<>(changed);
            rest.removeAll(culprits);
            keepPositive(ep, retry, "(組合：" + String.join("、", rest) + ")", source, again);
        }
    }

    private TestRow withRelations(SwaggerSpec.Endpoint ep, TestRow r) {
        if (dependencies.isEmpty() || r.values().containsKey(SpecialValues.BODY)) return r;
        Map<String, String> values = relations(ep, r.values(), TestRow.POSITIVE.equals(r.cls()) ? null : violatedParam(ep, r));
        return values.equals(r.values()) ? r : new TestRow(r.endpointKey(), r.cls(), values, r.violated(), r.source(), r.confirmed());
    }

    private Map<String, String> relations(SwaggerSpec.Endpoint ep, Map<String, String> values, String tested) {
        return dependencies.isEmpty() ? values : ParamDependencies.adjust(ep, dependencies, values, tested);
    }

    /**
     * 從基準列各送兩列：小的一邊不動、大的一邊改成相等，以及改成比小的一邊少一格（反過來大一格）。
     * 預期：說明有寫不能相等（&lt;）時相等也要被拒絕；寫了可以相等（≤）時相等要接受；不知道時相等只檢查非 5xx。
     * 反過來大一格預期被拒絕；API 接受時，說明有寫的記成疑似 API 錯誤，只靠命名或 Agent 的改成只檢查非 5xx（未證實）。
     */
    private void verifyDependencies(SwaggerSpec.Endpoint ep, Map<String, String> base) {
        for (ParamDependencies.Dependency d : dependencies) {
            if (!d.endpointKey().equals(ep.key)) continue;
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("endpoint", ep.key);
            result.put("rule", d.text());
            result.put("source", d.source().name());
            result.put("evidence", d.evidence());
            report.dependencies.add(result);
            ParamConstraint low = ep.param(d.low()), high = ep.param(d.high());
            String lv = base == null || low == null ? null : base.get(low.name);
            String hv = base == null || high == null ? null : base.get(high.name);
            if (ParamDependencies.compare(low, lv, hv) == null || outOfTime()) {
                result.put("status", DEP_NOT_CHECKED);
                result.put("reason", base == null ? "沒有基準列" : "基準列的值不能比較");
                continue;
            }
            boolean stated = d.source() == ParamDependencies.Source.DESCRIPTION && d.strict() != null;
            String rule = d.text() + "（" + sourceName(d) + "）";

            // 反過來大一格
            Map<String, String> over = shifted(base, high, ParamDependencies.shift(high, lv, -1), low, ParamDependencies.shift(low, hv, 1));
            String overStatus = null;
            String equalStatus = null;    // 反過來那一列送不出去時，狀態看相等這一列
            if (over != null) {
                String changed = changedName(base, over, high, low);
                String why = changed + ": 依賴 " + rule + "，反過來大一格";
                Resp resp = send(ep, over);
                result.put("reversedStatus", resp.status);
                if (resp.envIssue()) {
                    keepUnverified(List.of(new TestRow(ep.key, TestRow.NEG_4XX, over, why, "dependency", false)));
                } else if (resp.client()) {
                    addRow(ep, TestRow.NEG_4XX, over, why);
                    report.confirmed++;
                    overStatus = DEP_CONFIRMED;
                } else if (resp.server() || stated) {
                    keepNegative(ep, over, why, "dependency", resp);
                    overStatus = resp.server() ? DEP_CONFIRMED : DEP_SUSPECT;
                } else {
                    judge(ep, over, changed + ": " + ParamCandidateFinder.TO_JUDGE + "，依賴 " + rule + "，反過來大一格", resp);
                    overStatus = DEP_UNCONFIRMED;
                }
            }

            // 兩邊相等
            Map<String, String> equal = shifted(base, high, lv, low, hv);
            if (equal != null) {
                String changed = changedName(base, equal, high, low);
                String why = changed + ": 依賴 " + rule + "，兩邊相等";
                Resp resp = send(ep, equal);
                result.put("equalStatus", resp.status);
                if (resp.envIssue()) {
                    keepUnverified(List.of(new TestRow(ep.key, TestRow.JUDGE, equal, why, "dependency", false)));
                } else if (Boolean.TRUE.equals(d.strict())) {
                    if (resp.client()) {
                        addRow(ep, TestRow.NEG_4XX, equal, why);
                        report.confirmed++;
                        equalStatus = DEP_CONFIRMED;
                    } else if (resp.server() || stated) {
                        keepNegative(ep, equal, why, "dependency", resp);
                        if (!resp.server()) overStatus = DEP_SUSPECT;
                        else equalStatus = DEP_CONFIRMED;
                    } else {
                        judge(ep, equal, changed + ": " + ParamCandidateFinder.TO_JUDGE + "，" + why.substring(why.indexOf("依賴")), resp);
                        equalStatus = DEP_UNCONFIRMED;
                    }
                } else if (Boolean.FALSE.equals(d.strict()) && (resp.ok() || stated)) {
                    // 說明寫了可以相等：預期接受；被拒絕是規格和 API 不一致，不交給 Agent 改值
                    addRow(ep, TestRow.POSITIVE, equal, "");
                    if (resp.ok()) {
                        report.confirmed++;
                        equalStatus = DEP_CONFIRMED;
                    } else {
                        (resp.server() ? report.apiBugs : report.specMismatches).add(ep.key + " " + equal + "：" + why + "，說明寫可以相等，API 卻回 " + resp.status);
                        overStatus = resp.server() ? overStatus : DEP_SUSPECT;
                    }
                } else {
                    judge(ep, equal, changed + ": " + ParamCandidateFinder.TO_JUDGE + "，" + why.substring(why.indexOf("依賴")), resp);
                    equalStatus = DEP_UNCONFIRMED;
                }
            }
            result.put("status", overStatus != null ? overStatus : equalStatus != null ? equalStatus : DEP_NOT_CHECKED);
        }
    }

    /** shifted() 實際改的是哪個欄位（大的一邊不合自己的約束時改的是小的一邊），寫進測試列的原因 */
    private static String changedName(Map<String, String> base, Map<String, String> row, ParamConstraint high, ParamConstraint low) {
        return java.util.Objects.equals(row.get(high.name), base.get(high.name)) ? low.name : high.name;
    }

    /** 大的一邊改成 highValue；它不符合自己的約束時改小的一邊成 lowValue；都不行回傳 null。 */
    private static Map<String, String> shifted(Map<String, String> base, ParamConstraint high, String highValue,
                                               ParamConstraint low, String lowValue) {
        Map<String, String> out = new LinkedHashMap<>(base);
        if (highValue != null && high.validate(highValue) == null) {
            out.put(high.name, highValue);
            return out;
        }
        if (lowValue != null && low.validate(lowValue) == null) {
            out.put(low.name, lowValue);
            return out;
        }
        return null;
    }

    private void judge(SwaggerSpec.Endpoint ep, Map<String, String> values, String why, Resp resp) {
        String finding = ep.key + " " + values + "：" + why + "，API 回 " + resp.status;
        if (resp.server()) report.apiBugs.add(finding);
        else report.needsJudgement.add(finding);
        report.confirmed++;
        addRow(ep, TestRow.JUDGE, values, why);
    }

    private void addRow(SwaggerSpec.Endpoint ep, String cls, Map<String, String> values, String why) {
        if (!hasRow(ep.key, cls, values)) report.table.add(new TestRow(ep.key, cls, values, why, "dependency", false));
    }

    private static String sourceName(ParamDependencies.Dependency d) {
        return switch (d.source()) {
            case DESCRIPTION -> "說明文字";
            case NAMING -> "依命名推測";
            case AGENT -> "Agent 提出";
        };
    }

    /** id 的正常值要是真實存在的值，而且不能和邊界值同一個，否則正常和下邊界就只測到一類。 */
    private void addRealNormals(SwaggerSpec.Endpoint ep, Map<String, String> base) {
        for (ParamConstraint p : ParamRowValidator.rowParams(ep)) {
            if (!("path".equals(p.in) || ParamCandidateFinder.isId(p)) || ParamCandidateFinder.usesEnumeration(p)) continue;
            Set<String> ruleValues = new LinkedHashSet<>();
            ParamCandidateFinder.find(p).forEach(c -> ruleValues.add(c.value()));
            ruleValues.remove(ParamCandidateFinder.typical(p));
            if (base.get(p.name) != null && !ruleValues.contains(base.get(p.name))) continue;   // 基準列已經是真實的正常值
            int tries = 0;
            for (String v : namedValues(p)) {
                if (ruleValues.contains(v) || v.equals(base.get(p.name))) continue;
                if (++tries > MAX_ENUMERATION_TRIES || outOfTime()) break;
                Map<String, String> candidate = new LinkedHashMap<>(base);
                candidate.put(p.name, v);
                if (send(ep, candidate).ok()) {
                    if (!hasRow(ep.key, TestRow.POSITIVE, candidate)) report.table.add(new TestRow(ep.key, TestRow.POSITIVE, candidate, "", "real_api", false));
                    break;
                }
            }
        }
    }

    /** 沒有邊界可測的路徑參數，合法的等價類靠列舉：從真實 API 取值，實際送過成功才放進參數表。 */
    private void enumerateRealValues(SwaggerSpec.Endpoint ep, Map<String, String> base) {
        for (ParamConstraint p : ParamRowValidator.rowParams(ep)) {
            if (!ParamCandidateFinder.usesEnumeration(p)) continue;
            int have = 0;
            for (TestRow r : report.table.find(ep.key, TestRow.POSITIVE))
                if (r.values().get(p.name) != null) have++;
            int tries = 0;
            for (String v : harvestFor(p)) {
                if (have >= ParamCandidateFinder.ENUMERATION_VALID_TARGET || ++tries > MAX_ENUMERATION_TRIES || outOfTime()) break;
                Map<String, String> candidate = new LinkedHashMap<>(base);
                candidate.put(p.name, v);
                if (hasRow(ep.key, TestRow.POSITIVE, candidate)) continue;
                // 物件的 key 不一定是合法值（例如 status），被拒絕就不是這個參數的值，不列入
                if (send(ep, candidate).ok()) {
                    report.table.add(new TestRow(ep.key, TestRow.POSITIVE, candidate, "", "real_api", false));
                    have++;
                }
            }
        }
    }

    private void verifyPositive(SwaggerSpec.Endpoint ep, TestRow r, Map<String, String> base,
                                Set<Map<String, String>> done) {
        if (r.values().equals(base)) {
            if (done.add(base) && !hasRow(ep.key, TestRow.POSITIVE, base)) {
                report.table.add(r);
                report.confirmed++;
            }
            return;
        }

        Resp resp = send(ep, r.values());
        if (resp.ok()) {
            report.table.add(r);
            report.confirmed++;
            return;
        }
        if (resp.envIssue()) {
            keepUnverified(List.of(r));
            return;
        }

        // 可能是別的參數不對：一次只留一個不同的參數，其他換成基準列的值。
        // 每個不同的參數都要試完：其中一個過了，不代表其他參數的值也是合法的。
        boolean tried = false;
        for (Map.Entry<String, String> e : r.values().entrySet()) {
            if (e.getValue().equals(base.get(e.getKey()))) continue;
            tried = true;
            Map<String, String> candidate = new LinkedHashMap<>(base);
            candidate.put(e.getKey(), e.getValue());
            candidate = new LinkedHashMap<>(relations(ep, candidate, e.getKey()));
            if (ParamDependencies.violated(ep, dependencies, candidate) != null) continue;   // 不可能成立的組合
            resp = send(ep, candidate);
            if (resp.envIssue()) {
                keepUnverified(List.of(new TestRow(ep.key, TestRow.POSITIVE, candidate, "", r.source(), r.confirmed())));
            } else if (resp.ok()) {
                if (!hasRow(ep.key, TestRow.POSITIVE, candidate)) {
                    report.table.add(new TestRow(ep.key, TestRow.POSITIVE, candidate, "", r.source(), r.confirmed()));
                    report.rewritten++;
                }
            } else {
                keepPositive(ep, candidate, e.getKey(), r.source(), resp);
            }
        }
        if (!tried) keepPositive(ep, r.values(), "(未知參數)", r.source(), resp);
    }

    private void verifyNegative(SwaggerSpec.Endpoint ep, TestRow r, Map<String, String> base, Set<String> confirmedNeg) {
        String focus = violatedParam(ep, r);
        Map<String, String> values = new LinkedHashMap<>(r.values());
        if (base != null && focus != null) {
            values = new LinkedHashMap<>(base);
            values.put(focus, r.values().get(focus));
            values = relations(ep, values, focus);
        }
        Resp resp = send(ep, values);
        if (resp.envIssue()) {
            keepUnverified(List.of(r));
            return;
        }
        boolean rewritten = !values.equals(r.values());
        if (resp.client()) {
            report.table.add(new TestRow(ep.key, TestRow.NEG_4XX, values, r.violated(), r.source(), r.confirmed()));
            report.confirmed++;
            if (rewritten) report.rewritten++;
            if (focus != null) confirmedNeg.add(focus);
            else if (shapeParam(ep, r) != null) confirmedNeg.add(shapeParam(ep, r));
        } else {
            keepNegative(ep, values, r.violated(), r.source(), resp);
        }
    }

    /** 規則表假設會被拒絕的值：接受或拒絕都不算錯，只有 5xx 是 API 的錯；結果留給人判斷。 */
    private void verifyToJudge(SwaggerSpec.Endpoint ep, TestRow r, Map<String, String> base) {
        String focus = violatedParam(ep, r);
        Map<String, String> values = new LinkedHashMap<>(r.values());
        if (base != null && focus != null) {
            values = new LinkedHashMap<>(base);
            values.put(focus, r.values().get(focus));
            values = relations(ep, values, focus);
        }
        Resp resp = send(ep, values);
        if (resp.envIssue()) {
            keepUnverified(List.of(r));
            return;
        }
        String finding = ep.key + " " + values + "：" + r.violated() + "，API 回 " + resp.status;
        if (resp.server()) report.apiBugs.add(finding);
        else report.needsJudgement.add(finding);
        report.confirmed++;
        if (!hasRow(ep.key, TestRow.JUDGE, values)) report.table.add(new TestRow(ep.key, TestRow.JUDGE, values, r.violated(), r.source(), r.confirmed()));
    }

    private static TestRow shapeWithBase(SwaggerSpec.Endpoint ep, TestRow r, Map<String, String> base) {
        String raw = r.values().get(SpecialValues.BODY);
        if (raw == null) return r;
        Map<String, String> values = new LinkedHashMap<>(r.values());
        // 這一列測的是 body 的形狀：路徑、查詢參數也要是會成功的值，否則可能只是因為資源不存在才被拒絕
        for (ParamConstraint p : ParamRowValidator.rowParams(ep))
            if (!"body".equals(p.in) && base.containsKey(p.name)) values.put(p.name, base.get(p.name));
        values.put(SpecialValues.BODY, bodyWithBase(ep, raw, base));
        return new TestRow(r.endpointKey(), r.cls(), values, r.violated(), r.source(), r.confirmed());
    }

    /** 整段 body 裡的典型值換成基準列的值；不是物件或陣列的 body（故意寫錯的）原樣回傳。 */
    private static String bodyWithBase(SwaggerSpec.Endpoint ep, String raw, Map<String, String> base) {
        if (SpecialValues.MISSING.equals(raw)) return raw;
        JsonNode tree;
        try {
            tree = JSON.readTree(raw);
        } catch (Exception e) {
            return raw;   // 故意寫錯的 JSON
        }
        if (tree == null || !tree.isContainerNode()) return raw;
        for (ParamConstraint p : ParamRowValidator.rowParams(ep)) {
            String real = base.get(p.name);
            String typical = ParamCandidateFinder.typical(p);
            if (!"body".equals(p.in) || real == null || real.equals(typical) || SpecialValues.isToken(real)) continue;
            replaceTypical(tree, p.name.split("\\."), 0, typical, typedNode(p, real));
        }
        return tree.toString();
    }

    /** 沿著 a.b、items[].c 找到欄位，值還是典型值才換；被故意改過的值（要測的東西）不能動。 */
    private static void replaceTypical(JsonNode node, String[] path, int depth, String typical, JsonNode real) {
        if (node instanceof com.fasterxml.jackson.databind.node.ArrayNode arr) {
            for (JsonNode element : arr) replaceTypical(element, path, depth, typical, real);
            return;
        }
        if (!(node instanceof com.fasterxml.jackson.databind.node.ObjectNode o)) return;
        String field = path[depth].replace("[]", "");
        JsonNode child = o.get(field);
        if (child == null) return;
        if (depth < path.length - 1) {
            replaceTypical(child, path, depth + 1, typical, real);
        } else if (child instanceof com.fasterxml.jackson.databind.node.ArrayNode arr) {
            for (int i = 0; i < arr.size(); i++) if (arr.get(i).isValueNode() && arr.get(i).asText().equals(typical)) arr.set(i, real);
        } else if (child.isValueNode() && child.asText().equals(typical)) {
            o.set(field, real);
        }
    }

    private static JsonNode typedNode(ParamConstraint p, String value) {
        try {
            if (("integer".equals(p.type) || "number".equals(p.type)) && value.matches("-?\\d+(\\.\\d+)?")) return JSON.readTree(value);
            if ("boolean".equals(p.type) && value.matches("true|false")) return JSON.readTree(value);
        } catch (Exception ignored) {
            // 當文字處理
        }
        return JSON.getNodeFactory().textNode(value);
    }

    /** 預期拒絕卻沒有拒絕：預期不變，真實測試時這一列會失敗，這就是測試找到的問題。 */
    private void keepNegative(SwaggerSpec.Endpoint ep, Map<String, String> values, String why, String source, Resp resp) {
        String finding = ep.key + " " + values + "：" + why + "，但 API 回 " + resp.status;
        if (resp.server()) report.apiBugs.add(finding);
        else if (why.contains(ParamCandidateFinder.TO_JUDGE)) report.needsJudgement.add(finding);
        else report.apiSuspects.add(finding);
        if (!hasRow(ep.key, TestRow.NEG_4XX, values)) report.table.add(new TestRow(ep.key, TestRow.NEG_4XX, values, why, source, false));
    }

    /**
     * 只有回應真的表示資源不存在才算：409 這類是資料狀態衝突（例如庫存不足），id 本身是存在的，預期不能改。
     * 400 / 422 也可能是其他欄位的問題，所以這個 id 要是沒看過的值才算不存在。
     */
    private boolean meansNotFound(ParamConstraint p, String value, Resp resp) {
        if (resp.status == 404 || resp.status == 410) return true;
        return (resp.status == 400 || resp.status == 422) && !namedValues(p).contains(value);
    }

    /**
     * 預期接受卻被拒絕：預期不變。路徑參數和 id 例外：Swagger 無法寫出哪些值存在，這是資料狀態，不是 API 的錯。
     * 但 Swagger 的 enum 已經明寫這個值合法，被拒絕就是 API 和 Swagger 不一致，不能改成「資源不存在」藏起來。
     */
    private void keepPositive(SwaggerSpec.Endpoint ep, Map<String, String> values, String param, String source, Resp resp) {
        ParamConstraint p = ep.param(param);
        if (p != null && ("path".equals(p.in) || ParamCandidateFinder.isId(p)) && !p.enumValues.contains(values.get(p.name))
                && meansNotFound(p, values.get(p.name), resp)) {
            // 正常值只是佔位：真實的值由 addRealNormals 換上，不是要測的不存在資源
            if (values.get(p.name) != null && values.get(p.name).equals(ParamCandidateFinder.typical(p))) return;
            if (!hasRow(ep.key, TestRow.NEG_4XX, values)) {
                report.table.add(new TestRow(ep.key, TestRow.NEG_4XX, values, param + ": 資源不存在", source, false));
                report.reclassified++;
            }
            return;
        }
        String finding = ep.key + " " + values + "：" + param + " 符合 Swagger，但 API 回 " + resp.status;
        if (resp.server()) report.apiBugs.add(finding);
        else if (resp.status == ScriptStatusRepair.CONFLICT && spec.declaresStatus(ep, resp.status)) report.dataState.add(finding);
        else {
            report.specMismatches.add(finding);
            report.rejected.add(new Rejected(ep.key, values, param, resp.status, resp.body));
        }
        if (!hasRow(ep.key, TestRow.POSITIVE, values)) report.table.add(new TestRow(ep.key, TestRow.POSITIVE, values, "", source, false));
    }

    // ════════════════════════════════════════════════════════════════════════
    // 修基準列：一律程式先修，修不好且有修復 Agent 時才交給 Agent
    // ════════════════════════════════════════════════════════════════════════

    private Map<String, String> repairBase(SwaggerSpec.Endpoint ep, Map<String, String> start, Resp last) {
        Map<String, String> current = new LinkedHashMap<>(start);

        // 程式：路徑參數先換成真實 API 回傳過的值
        for (ParamConstraint p : ParamRowValidator.rowParams(ep)) {
            if (!"path".equals(p.in)) continue;
            List<String> real = harvestFor(p);
            if (!real.isEmpty()) current.put(p.name, real.get(0));
        }
        if (!current.equals(start)) {
            last = send(ep, current);
            if (last.ok()) return current;
        }

        // 程式：逐一參數試真實值。先每個參數各試一個（第 1 輪），再試第 2 個值……
        // 欄位多的 body 才不會把次數全用在前面幾個參數，輪不到真正有問題的那個
        List<ParamConstraint> params = ParamRowValidator.rowParams(ep);
        int tries = 0, limit = MAX_BASE_TRIES + params.size();
        tryReal:
        for (int round = 0; round < MAX_BASE_TRIES; round++) {
            boolean any = false;
            for (ParamConstraint p : params) {
                List<String> real = harvestFor(p);
                if (round >= real.size()) continue;
                any = true;
                Map<String, String> candidate = new LinkedHashMap<>(current);
                candidate.put(p.name, real.get(round));
                if (candidate.equals(current)) continue;
                if (++tries > limit || outOfTime()) break tryReal;
                last = send(ep, candidate);
                if (last.ok()) return candidate;
            }
            if (!any) break;
        }

        // 程式：一次換多個參數。id 要存在、數量又不能超過資料的限制時，只換一個永遠不會成功
        Map<String, String> relaxed = new LinkedHashMap<>(current);
        for (ParamConstraint p : ParamRowValidator.rowParams(ep)) {
            if (ParamCandidateFinder.isId(p) || !("integer".equals(p.type) || "number".equals(p.type))) continue;
            for (ParamCandidateFinder.Candidate c : ParamCandidateFinder.find(p))
                if (c.kind() == ParamCandidateFinder.Kind.VALID && c.partition().startsWith("BVA 下邊界")) relaxed.put(p.name, c.value());
        }
        for (int i = 0; i < MAX_BASE_TRIES && !outOfTime(); i++) {
            Map<String, String> candidate = new LinkedHashMap<>(relaxed);
            boolean more = i == 0;
            for (ParamConstraint p : ParamRowValidator.rowParams(ep)) {
                if (!"path".equals(p.in) && !ParamCandidateFinder.isId(p)) continue;
                List<String> real = harvestFor(p);
                if (real.isEmpty()) continue;
                candidate.put(p.name, real.get(Math.min(i, real.size() - 1)));
                more |= i < real.size();
            }
            if (!more) break;
            last = send(ep, candidate);
            if (last.ok()) return candidate;
        }

        return null;
    }

    /** 有 Swagger 約束可以違反，或是路徑參數（可以測資源不存在）。 */
    private static boolean canBeViolated(ParamConstraint p) {
        return "path".equals(p.in) || !p.enumValues.isEmpty() || p.minimum != null || p.maximum != null
                || p.minLength != null || p.maxLength != null || p.pattern != null || p.format != null
                || "integer".equals(p.type) || "number".equals(p.type) || "boolean".equals(p.type);
    }

    // ════════════════════════════════════════════════════════════════════════
    // DELETE：正向列不送（送了資源就沒了）
    // ════════════════════════════════════════════════════════════════════════

    private void verifyDelete(SwaggerSpec.Endpoint ep, List<TestRow> rows) {
        List<TestRow> positive = byClass(rows, TestRow.POSITIVE);
        ParamConstraint pathParam = ParamRowValidator.rowParams(ep).stream()
                .filter(p -> "path".equals(p.in)).findFirst().orElse(null);
        boolean created = pathParam != null && !positive.isEmpty() && deleteWhatWasCreated(ep, pathParam, positive.get(0));
        List<String> real = pathParam == null || created ? List.of() : namedValues(pathParam);

        if (created) {
            report.rewritten++;
        } else if (!real.isEmpty() && !positive.isEmpty()) {
            // 有真實的值就只留真實的值：猜的值在真實測試一定是 404
            for (String v : real.subList(0, Math.min(3, real.size()))) {
                Map<String, String> values = new LinkedHashMap<>(positive.get(0).values());
                values.put(pathParam.name, v);
                if (!hasRow(ep.key, TestRow.POSITIVE, values))
                    report.table.add(new TestRow(ep.key, TestRow.POSITIVE, values, "", "real_api", false));
            }
            report.rewritten++;
        } else {
            keepUnverified(positive);
            if (!positive.isEmpty())
                report.unresolved.add(ep.key + "：沒有真實的資源可以刪，正向列沒有確認");
        }

        for (TestRow r : rows) {
            if (TestRow.POSITIVE.equals(r.cls())) continue;
            if (!TestRow.NEG_4XX.equals(r.cls())) {
                report.table.add(r);
                continue;
            }
            // 只送違反路徑參數的列：其他列的路徑參數是合法的，送了可能真的刪掉資料
            String focus = violatedParam(ep, r);
            ParamConstraint fp = focus == null ? null : ep.param(focus);
            if (fp == null || !"path".equals(fp.in)) {
                keepUnverified(List.of(r));
                continue;
            }
            Resp resp = send(ep, r.values());
            if (resp.client()) {
                report.table.add(r);
                report.confirmed++;
            } else if (resp.envIssue()) {
                keepUnverified(List.of(r));
            } else {
                keepNegative(ep, r.values(), r.violated(), r.source(), resp);
            }
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 真實值
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 正向 DELETE：能建立就建立一筆、馬上真的刪掉確認，腳本也照做。
     * 這樣 API 原本的資料不會被刪，腳本可以重複執行，也不會留下測試資料。
     * @return 有確認到可以用這個方式測
     */
    private boolean deleteWhatWasCreated(SwaggerSpec.Endpoint delete, ParamConstraint pathParam, TestRow sample) {
        SwaggerSpec.Endpoint post = StateCleanup.postFor(spec, delete);
        Map<String, String> base = post == null ? null : postBases.get(post.key);
        if (base == null) return false;
        // 送 POST 前會先刪掉上一筆建立的資料（prepareState），留給其他端點的那一筆也會被刪，最後要補建回來
        boolean keptForOthers = liveCreated.containsKey(post.key);
        boolean confirmed = false;
        for (int i = 1; i <= DELETE_FIXTURES && !outOfTime(); i++) {
            Map<String, String> fixture = fixtureValues(post, base, i);
            Resp createdResp = send(post, fixture);
            String[] live = liveCreated.remove(post.key);
            if (!createdResp.ok() || live == null) continue;
            Map<String, String> values = new LinkedHashMap<>(sample.values());
            values.put(pathParam.name, live[1]);
            Resp deleted = send(delete, values);
            harvest.values().forEach(v -> v.remove(live[1]));
            if (!deleted.ok()) continue;
            values.remove(pathParam.name);
            String body = RequestBody.text(post, fixture);
            values.put(SpecialValues.FIXTURE, body == null ? "{}" : body);
            report.table.add(new TestRow(delete.key, TestRow.POSITIVE, values, "", "real_api", false));
            report.confirmed++;
            confirmed = true;
        }
        if (keptForOthers && !liveCreated.containsKey(post.key)) send(post, base);
        return confirmed;
    }

    /** 自由文字的欄位換成不會重複的值，建立這筆資料才不會和其他測試撞名。 */
    private static Map<String, String> fixtureValues(SwaggerSpec.Endpoint post, Map<String, String> base, int n) {
        Map<String, String> out = new LinkedHashMap<>(base);
        for (ParamConstraint p : ParamRowValidator.rowParams(post)) {
            if (!"body".equals(p.in) || !"string".equals(p.type) || !p.enumValues.isEmpty() || p.pattern != null || p.format != null) continue;
            String v = "fixture" + n;
            if (p.minLength != null && v.length() < p.minLength) v = v + "x".repeat(p.minLength - v.length());
            if (p.maxLength != null && v.length() > p.maxLength) v = v.substring(v.length() - p.maxLength);
            if (p.validate(v) == null) out.put(p.name, v);
        }
        return out;
    }

    private void harvestFromListEndpoints() {
        for (SwaggerSpec.Endpoint ep : spec.endpoints()) {
            if (!"GET".equals(ep.method) || ep.path.contains("{") || outOfTime()) continue;
            boolean needsInput = ep.params.stream().anyMatch(p -> p.required);
            if (!needsInput) send(ep, Map.of());
        }
        // 微服務：參照的資料在別的服務（服務相依圖），取那邊現在真的存在的值；單一服務時沒有
        for (Karate.micro.RelatedValues.Source s : related)
            for (String v : s.values()) addHarvest(SkeletonMerger.fuzzy(s.param()), v);
    }

    private void collect(String body) {
        if (body == null || body.isBlank()) return;
        try {
            walk(JSON.readTree(body), null);
        } catch (Exception ignored) {
            // 不是 JSON 的回應沒有值可以收
        }
    }

    private void walk(JsonNode n, String key) {
        if (n == null) return;
        if (n.isValueNode()) {
            if (!n.isNull() && key != null) addHarvest(key, n.asText());
        } else if (n.isArray()) {
            for (JsonNode c : n) walk(c, key);
        } else {
            Iterator<Map.Entry<String, JsonNode>> it = n.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                addHarvest(ANY_KEY, e.getKey());     // 很多列表 API 用 key 當名稱
                walk(e.getValue(), SkeletonMerger.fuzzy(e.getKey()));
            }
        }
    }

    private void addHarvest(String key, String value) {
        if (value == null || !value.matches("[\\w.\\-~@:+]{1,64}")) return;
        Set<String> set = harvest.computeIfAbsent(key, k -> new LinkedHashSet<>());
        if (set.size() < MAX_HARVEST_PER_KEY) set.add(value);
        if (collectingFrom != null) {
            Set<String> own = harvestByResource.computeIfAbsent(collectingFrom + "|" + key, k -> new LinkedHashSet<>());
            if (own.size() < MAX_HARVEST_PER_KEY) own.add(value);
        }
    }

    /**
     * 這個參數可以用的真實值：同名欄位優先，xxxId 也看 id。
     * 都沒有時才看物件的 key（有些列表 API 用 key 當名稱）：這只是猜測，
     * 一定要實際送過確認，所以不能用在不送出的 DELETE 正向列。
     */
    private List<String> harvestFor(ParamConstraint p) {
        List<String> named = namedValues(p);
        if (!named.isEmpty() || !"path".equals(p.in) || "integer".equals(p.type)) return named;
        Set<String> keys = new LinkedHashSet<>(harvest.getOrDefault(ANY_KEY, Set.of()));
        keys.removeIf(v -> p.validate(v) != null);
        return new ArrayList<>(keys);
    }

    private List<String> namedValues(ParamConstraint p) {
        Set<String> out = new LinkedHashSet<>();
        String name = SkeletonMerger.fuzzy(p.name.substring(p.name.lastIndexOf('.') + 1));
        if ("path".equals(p.in) && currentEndpoint != null) {
            // 路徑參數先看同一個資源回傳過的值
            String resource = resourceOf(currentEndpoint.path);
            out.addAll(harvestByResource.getOrDefault(resource + "|" + name, Set.of()));
            if (name.endsWith("id")) out.addAll(harvestByResource.getOrDefault(resource + "|id", Set.of()));
            out.removeIf(v -> p.validate(v) != null);
            if (!out.isEmpty()) return new ArrayList<>(out);
        }
        out.addAll(harvest.getOrDefault(name, Set.of()));
        if (name.endsWith("id")) out.addAll(harvest.getOrDefault("id", Set.of()));
        out.removeIf(v -> p.validate(v) != null);
        return new ArrayList<>(out);
    }

    // ════════════════════════════════════════════════════════════════════════
    // 發送
    // ════════════════════════════════════════════════════════════════════════

    public void setBaseRepair(BaseRepair baseRepair) {
        this.baseRepair = baseRepair;
    }

    /** 列表 API 回傳過、名稱對得上這個參數的真實值。 */
    public List<String> realValuesFor(ParamConstraint p) {
        return harvestFor(p);
    }

    /** 驗證結束後再送一列，Agent 重打和驗收用；建立的資料一樣會清掉。 */
    public int statusOf(TestRow row) {
        return Karate.micro.RequestGate.call(() -> statusNow(row));
    }

    private int statusNow(TestRow row) {
        SwaggerSpec.Endpoint ep = spec.endpoint(row.endpointKey());
        currentEndpoint = ep;
        Resp resp = send(ep, row.values());
        releaseCreated(ep.key);
        return resp.status;
    }

    private Resp send(SwaggerSpec.Endpoint ep, Map<String, String> values) {
        report.sent++;
        try {
            Thread.sleep(REQUEST_DELAY_MS);
            prepareState(ep, values);
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(buildUrl(ep, values)))
                    .timeout(Duration.ofSeconds(10));
            String body = RequestBody.text(ep, values);
            ApiAuth.applyHeaders(spec, b);
            for (ParamConstraint p : ParamRowValidator.rowParams(ep)) {
                if ("header".equals(p.in) && values.containsKey(p.name)) b.header(p.name, values.get(p.name));
            }
            if (body != null) b.header("Content-Type", values.getOrDefault(SpecialValues.CONTENT_TYPE, "application/json"));
            b.method(ep.method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body));
            HttpResponse<String> resp = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                collectingFrom = resourceOf(ep.path);
                collect(resp.body());
                rememberCreated(ep, resp.body());
                if ("PUT".equals(ep.method)) restoreOriginal(ep, buildUrl(ep, values));
            }
            boolean cached = resp.headers().firstValue("Age").map(a -> a.trim().matches("\\d+") && Long.parseLong(a.trim()) > 0).orElse(false);
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) lastOkCached = cached;
            return new Resp(resp.statusCode(), resp.body(), cached);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Resp(-1, "interrupted");
        } catch (Exception e) {
            return new Resp(-1, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    // ═════════════════════════════════
    // 測試資料不留下來：一列的結果不能受前一列影響
    // ═════════════════════════════════

    /** /a/{id}/b/{x} 的資源是 /a/{id}/b；/a 的資源是 /a。 */
    private static String resourceOf(String path) {
        return path.replaceAll("/\\{[^/}]+}$", "");
    }

    /** 送出前：刪掉上一列建立的資源；要修改的資源先記下原始內容。 */
    private void prepareState(SwaggerSpec.Endpoint ep, Map<String, String> values) throws Exception {
        if ("POST".equals(ep.method)) deleteCreated(ep.key);
        if ("PUT".equals(ep.method) && spec.endpoint("GET " + ep.path) != null) {
            String url = buildUrl(ep, values);
            if (!originals.containsKey(url)) {
                report.sent++;
                HttpRequest.Builder get = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10));
                ApiAuth.applyHeaders(spec, get);
                HttpResponse<String> resp = client.send(get.GET().build(), HttpResponse.BodyHandlers.ofString());
                originals.put(url, resp.statusCode() >= 200 && resp.statusCode() < 300 ? resp.body() : null);
            }
        }
    }

    private void rememberCreated(SwaggerSpec.Endpoint ep, String body) {
        SwaggerSpec.Endpoint delete = StateCleanup.deleteFor(spec, ep);
        if (delete == null) return;
        try {
            JsonNode n = JSON.readTree(body);
            String field = StateCleanup.idField(delete);
            JsonNode id = n == null ? null : n.has(field) ? n.get(field) : n.get("id");
            if (id == null || !id.isValueNode() || id.isNull()) return;
            String url = baseUrl + delete.path.replaceAll("\\{[^}]+}", URLEncoder.encode(id.asText(), StandardCharsets.UTF_8));
            liveCreated.put(ep.key, new String[]{url, id.asText()});
        } catch (Exception ignored) {
            // 回應不是 JSON，不知道建立了什麼，就不刪
        }
    }

    private void deleteCreated(String postKey) {
        String[] live = liveCreated.remove(postKey);
        if (live == null) return;
        report.sent++;
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(live[0])).timeout(Duration.ofSeconds(10));
            ApiAuth.applyHeaders(spec, b);
            client.send(b.DELETE().build(), HttpResponse.BodyHandlers.discarding());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // 刪不掉不影響驗證結果
        }
        // 這個 id 已經不存在，不能再當真實值用
        harvest.values().forEach(values -> values.remove(live[1]));
        harvestByResource.values().forEach(values -> values.remove(live[1]));
    }

    /** PUT 成功後立刻改回來：這一列改的值不能影響下一列（例如名稱不能重複、數量受庫存限制）。 */
    private void restoreOriginal(SwaggerSpec.Endpoint put, String url) {
        String body = originals.get(url);
        if (body == null || cannotRestore.contains(url)) return;
        body = onlyPutFields(body, StateCleanup.putFields(put));
        report.sent++;
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json");
            ApiAuth.applyHeaders(spec, b);
            HttpResponse<Void> resp = client.send(b.PUT(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.discarding());
            if (resp.statusCode() >= 300) {
                cannotRestore.add(url);
                report.unresolved.add(url + "：改過的資料無法還原，API 不接受用 GET 取得的內容再 PUT 回去（" + resp.statusCode() + "）");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            report.unresolved.add(url + "：改過的資料沒有還原");
        }
    }

    /** GET 回來的內容只留 PUT 接受的最上層欄位（多出來的 id、統計欄位會讓 PUT 被拒絕，資料就還原不了）。 */
    static String onlyPutFields(String body, List<String> fields) {
        if (fields.isEmpty()) return body;
        try {
            JsonNode n = JSON.readTree(body);
            if (n == null || !n.isObject()) return body;
            com.fasterxml.jackson.databind.node.ObjectNode out = JSON.createObjectNode();
            for (String f : fields) if (n.has(f) && !n.get(f).isNull()) out.set(f, n.get(f));
            return out.toString();
        } catch (Exception e) {
            return body;
        }
    }

    private void reportKeptData() {
        liveCreated.keySet().forEach(postKey -> report.unresolved.add(postKey + "：API 沒有其他資料，留下 1 筆測試資料給腳本用"));
    }

    /** API 還有其他資料就刪掉建立的資源；沒有的話留著，後面的端點需要一個真實存在的 id。 */
    private void releaseCreated(String postKey) {
        String[] live = liveCreated.get(postKey);
        if (live == null) return;
        SwaggerSpec.Endpoint delete = StateCleanup.deleteFor(spec, spec.endpoint(postKey));
        ParamConstraint pathParam = delete.param(StateCleanup.idField(delete));
        if (pathParam != null && namedValues(pathParam).stream().anyMatch(v -> !v.equals(live[1]))) deleteCreated(postKey);
    }

    private String buildUrl(SwaggerSpec.Endpoint ep, Map<String, String> values) {
        String path = ep.path;
        StringBuilder query = new StringBuilder();
        for (ParamConstraint p : ParamRowValidator.rowParams(ep)) {
            String v = values.get(p.name);
            if (v == null || SpecialValues.MISSING.equals(v)) continue;
            if (SpecialValues.BLANK.equals(v)) v = SpecialValues.BLANK_TEXT;
            String encoded = URLEncoder.encode(v, StandardCharsets.UTF_8).replace("+", "%20");
            if ("path".equals(p.in)) {
                path = path.replace("{" + p.name + "}", encoded);
            } else if ("query".equals(p.in)) {
                query.append(query.length() == 0 ? '?' : '&')
                        .append(URLEncoder.encode(p.name, StandardCharsets.UTF_8)).append('=').append(encoded);
            }
        }
        String authQuery = ApiAuth.queryString(spec);
        if (!authQuery.isEmpty()) query.append(query.length() == 0 ? '?' : '&').append(authQuery);
        return baseUrl + path + query;
    }

    // ════════════════════════════════════════════════════════════════════════

    private void keepUnverified(List<TestRow> rows) {
        report.table.addAll(rows);
        report.unverified += rows.size();
    }

    private boolean hasRow(String key, String cls, Map<String, String> values) {
        return report.table.find(key, cls).stream().anyMatch(r -> r.values().equals(values));
    }

    private boolean outOfTime() {
        return System.currentTimeMillis() > deadline || Thread.currentThread().isInterrupted();
    }

    private static List<TestRow> byClass(List<TestRow> rows, String cls) {
        List<TestRow> out = new ArrayList<>();
        for (TestRow r : rows) if (r.cls().equals(cls)) out.add(r);
        return out;
    }

    /** violated 欄位的格式是「參數名: 原因」。 */
    private static String violatedParam(SwaggerSpec.Endpoint ep, TestRow r) {
        if (r.values().containsKey(SpecialValues.BODY)) return null;    // 測的是整個 body，不是單一參數
        int colon = r.violated().indexOf(':');
        if (colon <= 0) return null;
        ParamConstraint p = ep.param(r.violated().substring(0, colon).trim());
        return p == null ? null : p.name;
    }

    /** 整個 body 的列如果是針對某個參數（例如陣列超過上限），「參數名: 原因」的參數。 */
    private static String shapeParam(SwaggerSpec.Endpoint ep, TestRow r) {
        int colon = r.violated().indexOf(':');
        if (colon <= 0) return null;
        ParamConstraint p = ep.param(r.violated().substring(0, colon).trim());
        return p == null ? null : p.name;
    }

    private static String shorten(String s) {
        if (s == null) return "";
        String one = s.replaceAll("\\s+", " ");
        return one.length() <= MAX_BODY_FOR_PROMPT ? one : one.substring(0, MAX_BODY_FOR_PROMPT) + "...";
    }

}
