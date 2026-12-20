package Karate.micro;

import Karate.tools.ParamRowValidator;
import Karate.tools.RequestBody;
import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;
import Karate.tools.SwaggerSpec;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * 服務相依圖（Service Dependency Graph，Ma et al. 2018）：哪個服務的哪個操作，用哪個參數參照另一個服務的資源。
 *
 * <p>SDG 一定是一份檔案，來源有兩種：
 * <ol>
 *   <li>使用者給的 SDG 檔（像 RestTestGen 給 ODG 一樣，由系統的設定或程式產生）</li>
 *   <li>使用者沒有時，用「AI 生成 SDG」（{@link Karate.agent.SdgAgent}）：AI 讀專案程式提出相依，
 *       程式檢查操作、參數、資源都在 Swagger 裡，引用的程式碼也真的在檔案裡，使用者確認後下載。
 *       這一步讀了原始碼，是白箱資訊；產生測試的部分仍然只看 Swagger。</li>
 * </ol>
 * 沒有 SDG 檔就不產生跨服務的測試（2026-12-20 起不再用名稱推測：名稱不同會漏，每個服務都叫 {id} 時會連錯）。
 *
 * <p>每一條「參照」產生的測試（Atlidakis et al. 2020 的 use-after-free 規則、Corradini et al. 2022 的錯誤情境）：
 * <ul>
 *   <li>參照存在：先在 B 建立資料，A 用它 → 2xx</li>
 *   <li>參照剛刪除：在 B 建立再刪除，A 用它 → 4xx</li>
 *   <li>參照不存在：符合格式但 B 沒有的值 → 4xx</li>
 *   <li>被參照時不能刪：A 建立參照後刪 B 的資料 → 4xx；A 的參照解除後再刪 → 2xx
 *       （只有 A 的操作是 POST、而且 B 的 DELETE 在 Swagger 有寫 409 時才產生）</li>
 * </ul>
 */
public final class ServiceDependencyGraph {

    /**
     * 一條相依：服務 from 的 operation 用參數 param 參照服務 to 的資源 resource（「/api/students/{studentId}」）。
     * kind 是 reference（有參數參照，產生測試）或 call（只記錄呼叫關係，不產生測試）。
     */
    public record Edge(String from, String operation, String param, String to, String resource, String kind, String source) {
        public String describe() {
            return "reference".equals(kind)
                    ? from + "." + operation + " 的 " + param + " → " + to + " " + resource
                    : from + "." + operation + " → " + to + "（呼叫）";
        }
    }

    private final List<Edge> edges;
    private final List<String> notes = new ArrayList<>();

    private ServiceDependencyGraph(List<Edge> edges) {
        this.edges = edges;
    }

    public List<Edge> edges() {
        return edges;
    }

    /** 產生測試時跳過的相依和原因。 */
    public List<String> notes() {
        return notes;
    }

    /**
     * SDG 檔的格式：
     * <pre>{"dependencies": [
     *   {"from": "enrollments", "operation": "POST /api/courses/{courseId}/enrollments", "param": "studentId",
     *    "to": "students", "resource": "/api/students/{studentId}"},
     *   {"from": "students", "operation": "DELETE /api/students/{studentId}", "to": "enrollments"}
     * ]}</pre>
     * 沒有 param 和 resource 的是「呼叫」，只記錄不產生測試。
     */
    public static ServiceDependencyGraph parse(String json) {
        JsonNode root = MicroTargets.read(json);
        List<Edge> out = new ArrayList<>();
        for (JsonNode d : root.path("dependencies")) {
            String param = d.path("param").asText(null);
            String resource = d.path("resource").asText(null);
            boolean ref = param != null && resource != null;
            out.add(new Edge(d.path("from").asText(), d.path("operation").asText(), param, d.path("to").asText(),
                    resource, ref ? "reference" : "call", "sdg"));
        }
        return new ServiceDependencyGraph(out);
    }

    // ═════════════════════════════════
    // 產生跨服務的 Karate 測試
    // ═════════════════════════════════

    /**
     * @param specs     （服務名稱, 操作）→ 有這個操作的 Swagger；先找那個服務自己的，兩個服務有同名操作時才不會拿錯
     * @param urls      服務名稱 → 要送去的 base URL（從 gateway 測時全部是 gateway）
     * @param bases     操作 → 真的被 API 接受過的一列參數（B 線的基準列）；「服務名稱 操作」的優先
     * @param getStatus 送 GET 回傳狀態碼，用來確認「不存在」的值真的不存在
     */
    public String feature(BiFunction<String, String, SwaggerSpec> specs, Map<String, String> urls,
                          Map<String, Map<String, String>> bases, Function<String, Integer> getStatus) {
        return generate(specs, urls, bases, getStatus).feature();
    }

    /** 一條參照產生了幾個案例；note 是沒產生或少產生的原因（沒有就是 null）。 */
    public record Relation(int number, Edge edge, int cases, String note) {
        public String describe() {
            return "關係 " + number + "：" + cases + " 個　" + edge.describe() + (note == null ? "" : "（" + note + "）");
        }
    }

    /** 跨服務腳本和每一條參照的案例數。 */
    public record Generated(String feature, List<Relation> relations, List<Edge> calls) {
        public int cases() {
            return relations.stream().mapToInt(Relation::cases).sum();
        }

        /** 有產生案例的參照條數。 */
        public int relationsWithCases() {
            return (int) relations.stream().filter(r -> r.cases() > 0).count();
        }

        /** 「共 11 個，3 條參照」。 */
        public String describe() {
            return "共 " + cases() + " 個，" + relationsWithCases() + " 條參照"
                    + (relationsWithCases() < relations.size() ? "（另外 " + (relations.size() - relationsWithCases()) + " 條沒有產生）" : "");
        }
    }

    public Generated generate(BiFunction<String, String, SwaggerSpec> specs, Map<String, String> urls,
                              Map<String, Map<String, String>> bases, Function<String, Integer> getStatus) {
        List<Relation> relations = new ArrayList<>();
        List<Edge> calls = new ArrayList<>();
        StringBuilder body = new StringBuilder();
        int n = 0;
        for (Edge e : edges) {
            if (!"reference".equals(e.kind())) { calls.add(e); continue; }
            int before = notes.size();
            List<String> scenarios = scenarios(e, specs, urls, bases, getStatus);
            int number = relations.size() + 1;
            String note = notes.size() == before ? null : notes.subList(before, notes.size()).stream()
                    .map(x -> x.startsWith(e.describe() + "：") ? x.substring(e.describe().length() + 1) : x)
                    .collect(java.util.stream.Collectors.joining("；"));
            relations.add(new Relation(number, e, scenarios.size(), note));
            for (String s : scenarios)
                body.append("  #SDG-").append(String.format("%03d", ++n)).append(" 關係 ").append(number).append('\n').append(s).append('\n');
        }
        Generated counts = new Generated("", relations, calls);
        StringBuilder f = new StringBuilder();
        f.append("Feature: 跨服務測試（服務相依圖 SDG）\n\n");
        f.append("  # 案例數：").append(counts.describe()).append('\n');
        for (Relation r : relations) f.append("  #   ").append(r.describe()).append('\n');
        for (Edge c : calls) f.append("  #   呼叫，只記錄、不產生測試：").append(c.describe()).append('\n');
        f.append("  # 每一條參照產生：參照存在 → 2xx、剛刪除 → 4xx、不存在 → 4xx、被參照時不能刪 → 4xx 再解除後可以刪 → 2xx\n\n");
        f.append(body);
        return new Generated(f.toString(), relations, calls);
    }

    private List<String> scenarios(Edge e, BiFunction<String, String, SwaggerSpec> specs, Map<String, String> urls,
                                   Map<String, Map<String, String>> bases, Function<String, Integer> getStatus) {
        List<String> out = new ArrayList<>();
        SwaggerSpec callerSpec = specs.apply(e.from(), e.operation());
        SwaggerSpec.Endpoint caller = callerSpec == null ? null : callerSpec.endpoint(e.operation());
        String collection = e.resource().replaceAll("/\\{[^/}]+}$", "");
        String idName = e.resource().replaceAll("^.*/\\{([^/}]+)}$", "$1");
        SwaggerSpec ownerSpec = specs.apply(e.to(), "POST " + collection);
        SwaggerSpec.Endpoint create = ownerSpec == null ? null : ownerSpec.endpoint("POST " + collection);
        SwaggerSpec.Endpoint delete = ownerSpec == null ? null : ownerSpec.endpoint("DELETE " + e.resource());
        if (caller == null) { notes.add(e.describe() + "：Swagger 裡沒有這個操作"); return out; }
        ParamConstraint ref = caller.param(e.param());
        if (ref == null) { notes.add(e.describe() + "：操作沒有這個參數"); return out; }
        if ("path".equals(ref.in) && !caller.path.endsWith("{" + ref.name + "}") && caller.path.matches(".*\\{" + ref.name + "}.*\\{[^}]+}.*")) {
            notes.add(e.describe() + "：參照在路徑中間、後面還有別的資源 id，資料是巢狀的，這一版不產生");
            return out;
        }
        Map<String, String> callerBase = base(bases, e.from(), caller.key);
        if (callerBase == null) { notes.add(e.describe() + "：" + caller.key + " 沒有被 API 接受過的基準列"); return out; }
        String callerUrl = urls.getOrDefault(e.from(), urls.get(MicroTargets.GATEWAY));
        String ownerUrl = urls.getOrDefault(e.to(), urls.get(MicroTargets.GATEWAY));
        // 跨服務的錯（例如剛刪除還被當成存在）只有這些案例抓得到，全部放重要、進回歸集
        String tags = "  @important @regression @cross-service @sdg @target-cross-service";

        // 參照不存在：符合格式、但 B 查不到的值
        String missing = missingValue(callerBase.get(ref.name), createdIdSample(create, bases, e.to(), idName), e.resource(), idName, ownerUrl, getStatus);
        if (missing != null) {
            out.add(tags + " @ref-missing\n  Scenario: [SDG] 參照不存在：" + caller.key + " 的 " + ref.name + " 用 " + e.to() + " 沒有的值\n"
                    + call(caller, callerBase, ref, "'" + esc(missing) + "'", callerUrl)
                    + "    Then assert responseStatus >= 400 && responseStatus < 500\n");
        } else notes.add(e.describe() + "：找不到確定不存在的值，沒有產生「參照不存在」");

        if (create == null || base(bases, e.to(), create.key) == null) {
            notes.add(e.describe() + "：" + e.to() + " 沒有可以用的 POST " + collection + "，只產生「參照不存在」");
            return out;
        }
        Map<String, String> createBase = base(bases, e.to(), create.key);

        // 參照存在
        out.add(tags + " @ref-exists\n  Scenario: [SDG] 參照存在：" + caller.key + " 的 " + ref.name + " 用 " + e.to() + " 剛建立的資料\n"
                + createRef(create, createBase, idName, ownerUrl, e.resource())
                + call(caller, callerBase, ref, "latgaRefId", callerUrl)
                + "    Then assert responseStatus >= 200 && responseStatus < 300\n"
                + "    * def latgaCaller = response\n"
                + releaseCaller(caller, callerBase, ref, callerUrl, callerSpec)
                + deleteRef(delete, ownerUrl, e.resource(), false));

        if (delete != null) {
            // 參照剛刪除
            out.add(tags + " @ref-deleted\n  Scenario: [SDG] 參照剛刪除：" + caller.key + " 的 " + ref.name + " 用 " + e.to() + " 剛刪除的資料\n"
                    + createRef(create, createBase, idName, ownerUrl, e.resource())
                    + deleteRef(delete, ownerUrl, e.resource(), true)
                    + call(caller, callerBase, ref, "latgaRefId", callerUrl)
                    + "    Then assert responseStatus >= 400 && responseStatus < 500\n");

            // 被參照時不能刪
            if ("POST".equals(caller.method) && ownerSpec.declaresStatus(delete, 409)) {
                out.add(tags + " @ref-in-use\n  Scenario: [SDG] 被參照時不能刪：" + e.to() + " 的資料被 " + caller.key + " 參照時刪除\n"
                        + createRef(create, createBase, idName, ownerUrl, e.resource())
                        + call(caller, callerBase, ref, "latgaRefId", callerUrl)
                        + "    Then assert responseStatus >= 200 && responseStatus < 300\n"
                        + "    * def latgaCaller = response\n"
                        + "    Given url '" + ownerUrl + "'\n"
                        + "    And path " + pathExpr(e.resource(), Map.of(), ref(idName, "latgaRefId")) + "\n"
                        + "    When method delete\n"
                        + "    Then assert responseStatus >= 400 && responseStatus < 500\n"
                        + releaseCaller(caller, callerBase, ref, callerUrl, callerSpec)
                        + deleteRef(delete, ownerUrl, e.resource(), callerReleasable(caller, callerSpec)));
            }
        } else notes.add(e.describe() + "：" + e.to() + " 沒有 DELETE " + e.resource() + "，沒有產生「剛刪除」和「被參照時不能刪」");
        return out;
    }

    /** 基準列：先找「服務名稱 操作」（那個服務自己確認過的），沒有再找只有操作的。 */
    static Map<String, String> base(Map<String, Map<String, String>> bases, String service, String operation) {
        Map<String, String> own = bases.get(service + " " + operation);
        return own != null ? own : bases.get(operation);
    }

    /** 在被參照的服務建立一筆資料，id 放在 latgaRefId。學號這種自己指定的 id，先刪掉同一筆，避免上一次留下來。 */
    private static String createRef(SwaggerSpec.Endpoint create, Map<String, String> base, String idName, String url, String resource) {
        StringBuilder s = new StringBuilder();
        if (base.containsKey(idName)) {
            s.append("    Given url '").append(url).append("'\n")
                    .append("    And path ").append(pathExpr(resource, Map.of(idName, base.get(idName)), Map.of())).append('\n')
                    .append("    When method delete\n");
        }
        s.append("    Given url '").append(url).append("'\n")
                .append("    And path ").append(pathExpr(create.path, base, Map.of())).append('\n');
        s.append(headersAndQuery(create, base, null, null));
        String body = RequestBody.text(create, base);
        if (body != null) s.append("    And request ").append(body).append('\n');
        s.append("    When method post\n")
                .append("    Then assert responseStatus >= 200 && responseStatus < 300\n")
                .append("    * def latgaRefId = response.").append(idName).append(" != null ? response.").append(idName).append(" : response.id\n");
        return s.toString();
    }

    private static String deleteRef(SwaggerSpec.Endpoint delete, String url, String resource, boolean mustSucceed) {
        if (delete == null) return "";
        return "    Given url '" + url + "'\n"
                + "    And path " + pathExpr(resource, Map.of(), ref(resource.replaceAll("^.*/\\{([^/}]+)}$", "$1"), "latgaRefId")) + "\n"
                + "    When method delete\n"
                + (mustSucceed ? "    Then assert responseStatus >= 200 && responseStatus < 300\n" : "");
    }

    /** 送出 A 的操作，參照的參數換成 refExpr（Karate 的運算式）。 */
    private static String call(SwaggerSpec.Endpoint ep, Map<String, String> base, ParamConstraint ref, String refExpr, String url) {
        StringBuilder s = new StringBuilder();
        s.append("    Given url '").append(url).append("'\n")
                .append("    And path ").append(pathExpr(ep.path, base, "path".equals(ref.in) ? ref(ref.name, refExpr) : Map.of())).append('\n');
        s.append(headersAndQuery(ep, base, ref, refExpr));
        if ("body".equals(ref.in)) {
            ObjectNode tree = RequestBody.tree(ep, base);
            s.append("    * def latgaBody = ").append(tree).append('\n')
                    .append("    * set latgaBody.").append(ref.name).append(" = ").append(refExpr).append('\n')
                    .append("    And request latgaBody\n");
        } else {
            String body = RequestBody.text(ep, base);
            if (body != null) s.append("    And request ").append(body).append('\n');
        }
        s.append("    When method ").append(ep.method.toLowerCase()).append('\n');
        return s.toString();
    }

    /** A 的操作建立了東西（POST），而且有對應的 DELETE：解除參照。 */
    private static String releaseCaller(SwaggerSpec.Endpoint caller, Map<String, String> base, ParamConstraint ref,
                                        String url, SwaggerSpec spec) {
        if (!callerReleasable(caller, spec)) return "";
        SwaggerSpec.Endpoint del = itemDelete(caller, spec);
        String idName = del.path.replaceAll("^.*/\\{([^/}]+)}$", "$1");
        Map<String, String> exprs = new LinkedHashMap<>();
        if ("path".equals(ref.in)) exprs.put(ref.name, "latgaRefId");
        exprs.put(idName, "latgaCaller." + idName);
        return "    Given url '" + url + "'\n"
                + "    And path " + pathExpr(del.path, base, exprs) + "\n"
                + "    When method delete\n";
    }

    private static boolean callerReleasable(SwaggerSpec.Endpoint caller, SwaggerSpec spec) {
        return "POST".equals(caller.method) && itemDelete(caller, spec) != null;
    }

    private static SwaggerSpec.Endpoint itemDelete(SwaggerSpec.Endpoint caller, SwaggerSpec spec) {
        for (SwaggerSpec.Endpoint ep : spec.endpoints())
            if ("DELETE".equals(ep.method) && ep.path.matches(java.util.regex.Pattern.quote(caller.path) + "/\\{[^/}]+}")) return ep;
        return null;
    }

    private static String headersAndQuery(SwaggerSpec.Endpoint ep, Map<String, String> base, ParamConstraint ref, String refExpr) {
        StringBuilder s = new StringBuilder();
        for (ParamConstraint p : ParamRowValidator.rowParams(ep)) {
            boolean isRef = ref != null && ref.name.equals(p.name) && ref.in.equals(p.in);
            String v = isRef ? refExpr : base.containsKey(p.name) ? "'" + esc(base.get(p.name)) + "'" : null;
            if (v == null) continue;
            if ("header".equals(p.in)) s.append("    And header ").append(p.name).append(" = ").append(v).append('\n');
            if ("query".equals(p.in)) s.append("    And param ").append(p.name).append(" = ").append(v).append('\n');
        }
        return s.toString();
    }

    /** '/api/courses/' + latgaRefId + '/enrollments' 這種 Karate 運算式。 */
    static String pathExpr(String path, Map<String, String> values, Map<String, String> exprs) {
        StringBuilder s = new StringBuilder("'");
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\{([^/}]+)}").matcher(path);
        int last = 0;
        while (m.find()) {
            s.append(esc(path.substring(last, m.start())));
            String name = m.group(1);
            if (exprs.containsKey(name)) s.append("' + ").append(exprs.get(name)).append(" + '");
            else if (values.containsKey(name)) s.append(esc(values.get(name)));
            else s.append('{').append(name).append('}');
            last = m.end();
        }
        s.append(esc(path.substring(last))).append("'");
        return s.toString().replace(" + ''", "").replace("'' + ", "");
    }

    private static Map<String, String> ref(String name, String expr) {
        return name == null ? Map.of() : Map.of(name, expr);
    }

    private static String createdIdSample(SwaggerSpec.Endpoint create, Map<String, Map<String, String>> bases, String service, String idName) {
        Map<String, String> b = create == null ? null : base(bases, service, create.key);
        return b == null ? null : b.get(idName);
    }

    /**
     * 符合格式、但被參照的服務查不到的值：數字用很大的數，字串把數字換成 9、8、7（格式不變）。
     * 每個候選值都送 GET 確認回 404 才用。
     */
    static String missingValue(String callerValue, String createdSample, String resource, String idName, String url,
                               Function<String, Integer> getStatus) {
        String sample = callerValue != null ? callerValue : createdSample;
        List<String> candidates = new ArrayList<>();
        if (sample == null || sample.matches("\\d+")) {
            candidates.addAll(List.of("99999999", "9999999", "999999"));
        } else {
            for (char c : new char[]{'9', '8', '7'}) candidates.add(sample.replaceAll("\\d", String.valueOf(c)));
        }
        for (String c : candidates) {
            if (c.equals(sample)) continue;
            String target = url + resource.replace("{" + idName + "}", c);
            Integer status = getStatus.apply(target);
            if (status != null && status == 404) return c;
        }
        return null;
    }

    private static String esc(String s) {
        return s.replace("\\", "\\\\").replace("'", "\\'");
    }
}
