package Karate.micro;

import Karate.tools.ParamRowValidator;
import Karate.tools.RequestBody;
import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;
import Karate.tools.SwaggerSpec;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 服務相依圖（Service Dependency Graph，Ma et al. 2018）：哪個服務的哪個操作，用哪個參數參照另一個服務的資源。
 *
 * <p>來源有兩種：
 * <ol>
 *   <li>使用者給的 SDG 檔（像 RestTestGen 給 ODG 一樣，由系統的設定或程式產生）</li>
 *   <li>沒有給時用名稱推測：服務 A 的操作有參數 p，服務 B 有資源路徑 /x/{p}（最後一段剛好是 {p}），
 *       就當成 A 用 p 參照 B 的資源。只看名稱和結構，不寫死任何 API。</li>
 * </ol>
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

    /** 沒有 SDG 檔時，用名稱推測參照（服務名稱 → 這個服務的 Swagger）。 */
    public static ServiceDependencyGraph infer(Map<String, SwaggerSpec> services) {
        // 每個服務的資源：最後一段是 {x} 的路徑 → x
        Map<String, String[]> resources = new LinkedHashMap<>(); // 參數名稱 → {服務, 資源路徑}
        for (Map.Entry<String, SwaggerSpec> s : services.entrySet())
            for (String path : s.getValue().paths()) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("/\\{([^/}]+)}$").matcher(path);
                if (m.find() && !path.substring(0, m.start()).contains("{")) resources.putIfAbsent(m.group(1), new String[]{s.getKey(), path});
            }
        List<Edge> out = new ArrayList<>();
        for (Map.Entry<String, SwaggerSpec> s : services.entrySet())
            for (SwaggerSpec.Endpoint ep : s.getValue().endpoints())
                for (ParamConstraint p : ParamRowValidator.rowParams(ep)) {
                    if (p.name.contains(".") || p.name.contains("[]")) continue;
                    String[] r = resources.get(p.name);
                    if (r == null || r[0].equals(s.getKey())) continue;
                    out.add(new Edge(s.getKey(), ep.key, p.name, r[0], r[1], "reference", "name"));
                }
        return new ServiceDependencyGraph(out);
    }

    /** 兩個來源合在一起，同一條參照只留一條（SDG 檔優先）。 */
    public ServiceDependencyGraph plus(ServiceDependencyGraph other) {
        List<Edge> out = new ArrayList<>(edges);
        Set<String> seen = new LinkedHashSet<>();
        for (Edge e : edges) seen.add(e.operation() + "|" + e.param() + "|" + e.to());
        for (Edge e : other.edges) if (seen.add(e.operation() + "|" + e.param() + "|" + e.to())) out.add(e);
        return new ServiceDependencyGraph(out);
    }

    // ═════════════════════════════════
    // 產生跨服務的 Karate 測試
    // ═════════════════════════════════

    /**
     * @param specs     操作 → 有這個操作的 Swagger
     * @param urls      服務名稱 → 要送去的 base URL（從 gateway 測時全部是 gateway）
     * @param bases     操作 → 真的被 API 接受過的一列參數（B 線的基準列）
     * @param getStatus 送 GET 回傳狀態碼，用來確認「不存在」的值真的不存在
     */
    public String feature(Function<String, SwaggerSpec> specs, Map<String, String> urls,
                          Map<String, Map<String, String>> bases, Function<String, Integer> getStatus) {
        StringBuilder f = new StringBuilder();
        f.append("Feature: 跨服務測試（服務相依圖 SDG）\n\n");
        f.append("  # 每一條參照產生：參照存在 → 2xx、剛刪除 → 4xx、不存在 → 4xx、被參照時不能刪 → 4xx 再解除後可以刪 → 2xx\n");
        for (Edge e : edges) f.append("  # ").append(e.source().equals("sdg") ? "SDG 檔" : "名稱推測").append("：").append(e.describe()).append('\n');
        f.append('\n');
        int n = 0;
        for (Edge e : edges) {
            if (!"reference".equals(e.kind())) continue;
            List<String> scenarios = scenarios(e, specs, urls, bases, getStatus);
            for (String s : scenarios) f.append("  #SDG-").append(String.format("%03d", ++n)).append('\n').append(s).append('\n');
        }
        return f.toString();
    }

    private List<String> scenarios(Edge e, Function<String, SwaggerSpec> specs, Map<String, String> urls,
                                   Map<String, Map<String, String>> bases, Function<String, Integer> getStatus) {
        List<String> out = new ArrayList<>();
        SwaggerSpec callerSpec = specs.apply(e.operation());
        SwaggerSpec.Endpoint caller = callerSpec == null ? null : callerSpec.endpoint(e.operation());
        String collection = e.resource().replaceAll("/\\{[^/}]+}$", "");
        String idName = e.resource().replaceAll("^.*/\\{([^/}]+)}$", "$1");
        SwaggerSpec ownerSpec = specs.apply("POST " + collection);
        SwaggerSpec.Endpoint create = ownerSpec == null ? null : ownerSpec.endpoint("POST " + collection);
        SwaggerSpec.Endpoint delete = ownerSpec == null ? null : ownerSpec.endpoint("DELETE " + e.resource());
        if (caller == null) { notes.add(e.describe() + "：Swagger 裡沒有這個操作"); return out; }
        ParamConstraint ref = caller.param(e.param());
        if (ref == null) { notes.add(e.describe() + "：操作沒有這個參數"); return out; }
        if ("path".equals(ref.in) && !caller.path.endsWith("{" + ref.name + "}") && caller.path.matches(".*\\{" + ref.name + "}.*\\{[^}]+}.*")) {
            notes.add(e.describe() + "：參照在路徑中間、後面還有別的資源 id，資料是巢狀的，這一版不產生");
            return out;
        }
        Map<String, String> callerBase = bases.get(caller.key);
        if (callerBase == null) { notes.add(e.describe() + "：" + caller.key + " 沒有被 API 接受過的基準列"); return out; }
        String callerUrl = urls.getOrDefault(e.from(), urls.get(MicroTargets.GATEWAY));
        String ownerUrl = urls.getOrDefault(e.to(), urls.get(MicroTargets.GATEWAY));
        String tags = "  @cross-service @sdg @target-cross-service";

        // 參照不存在：符合格式、但 B 查不到的值
        String missing = missingValue(callerBase.get(ref.name), createdIdSample(create, bases, idName), e.resource(), idName, ownerUrl, getStatus);
        if (missing != null) {
            out.add(tags + " @ref-missing\n  Scenario: [SDG] 參照不存在：" + caller.key + " 的 " + ref.name + " 用 " + e.to() + " 沒有的值\n"
                    + call(caller, callerBase, ref, "'" + esc(missing) + "'", callerUrl)
                    + "    Then assert responseStatus >= 400 && responseStatus < 500\n");
        } else notes.add(e.describe() + "：找不到確定不存在的值，沒有產生「參照不存在」");

        if (create == null || bases.get(create.key) == null) {
            notes.add(e.describe() + "：" + e.to() + " 沒有可以用的 POST " + collection + "，只產生「參照不存在」");
            return out;
        }
        Map<String, String> createBase = bases.get(create.key);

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

    private static String createdIdSample(SwaggerSpec.Endpoint create, Map<String, Map<String, String>> bases, String idName) {
        if (create == null || bases.get(create.key) == null) return null;
        return bases.get(create.key).get(idName);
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
