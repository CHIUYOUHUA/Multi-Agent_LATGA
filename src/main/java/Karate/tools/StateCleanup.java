package Karate.tools;

import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 測試不能改變 API 的資料，否則下一列、下一輪的結果都會被影響（重複名稱回 409、資料不見回 404）。
 * 只動這個測試自己建立或修改的資源：POST 建立的要刪掉，PUT 改過的要改回來。
 */
public final class StateCleanup {

    private static final Set<String> MARKERS = Set.of("latgaCreatedField", "latgaHttp", "latgaBaseUrl", "latgaBefore", "latgaPutFields");
    private static final Pattern URL_STEP = Pattern.compile("^\\*\\s+url\\s+(.+)$");
    private static final Pattern PATH_STEP = Pattern.compile("^(?:Given|And|When|\\*)\\s+path\\s+'([^']+)'\\s*$");
    private static final Pattern PUT_STEP = Pattern.compile("^(?:When|And|\\*)\\s+method\\s+put\\s*$", Pattern.CASE_INSENSITIVE);

    /** 「先建立再刪除」的 Outline 建立的那一筆的路徑；DELETE 沒有成功時 afterScenario 依這個刪掉 */
    static final String FIXTURE_PATH = "latgaFixturePath";

    private StateCleanup() {}

    /** 建立資源的 POST 對應的 DELETE：POST /a 配 DELETE /a/{id}；沒有回傳 null。 */
    static SwaggerSpec.Endpoint deleteFor(SwaggerSpec spec, SwaggerSpec.Endpoint post) {
        if (!"POST".equals(post.method)) return null;
        String prefix = post.path.replaceAll("/+$", "") + "/";
        for (SwaggerSpec.Endpoint e : spec.endpoints()) {
            if ("DELETE".equals(e.method) && e.path.startsWith(prefix) && e.path.substring(prefix.length()).matches("\\{[^/}]+}")) return e;
        }
        return null;
    }

    /** DELETE 對應的 POST；deleteFor 的反向。 */
    static SwaggerSpec.Endpoint postFor(SwaggerSpec spec, SwaggerSpec.Endpoint delete) {
        for (SwaggerSpec.Endpoint e : spec.endpoints()) if (deleteFor(spec, e) == delete) return e;
        return null;
    }

    /** DELETE 路徑參數的名稱，例如 /a/{orderId} 是 orderId。 */
    static String idField(SwaggerSpec.Endpoint delete) {
        for (ParamConstraint p : delete.params) if ("path".equals(p.in)) return p.name;
        return "id";
    }

    /**
     * PUT 的 request body 在 Swagger 定義的最上層欄位。還原時只送這些：GET 回來的內容常多了 id、統計欄位，
     * 原封不動 PUT 回去會被拒絕（400），資料就沒有還原，腳本第二次執行會失敗。沒有定義 body 欄位時回傳空的。
     */
    public static List<String> putFields(SwaggerSpec.Endpoint put) {
        Set<String> out = new LinkedHashSet<>();
        if (put == null) return new ArrayList<>();
        for (ParamConstraint p : ParamRowValidator.rowParams(put)) {
            if (!"body".equals(p.in)) continue;
            String top = p.name.split("[.\\[]", 2)[0];
            if (!top.isEmpty()) out.add(top);
        }
        return new ArrayList<>(out);
    }

    /** 在 Background 加上清理，並讓每個 PUT 先記下資源原本的內容。 */
    public static String applyToScript(String script, SwaggerSpec spec) {
        if (script == null) return null;
        Map<String, String> created = new LinkedHashMap<>();
        for (SwaggerSpec.Endpoint e : spec.endpoints()) {
            SwaggerSpec.Endpoint delete = deleteFor(spec, e);
            if (delete != null) created.put(e.path.replaceAll("/+$", ""), idField(delete));
        }

        String eol = script.contains("\r\n") ? "\r\n" : "\n";
        List<String> out = new ArrayList<>();
        String urlExpression = null;
        String path = null;
        int insert = -1;
        boolean inBackground = false, restoresPut = false;
        for (String line : script.split("\r?\n", -1)) {
            String t = line.trim();
            if (MARKERS.stream().anyMatch(t::contains)) continue;
            if (t.startsWith("Background:")) inBackground = true;
            else if (t.startsWith("Scenario")) {
                inBackground = false;
                path = null;
            }
            Matcher pathStep = PATH_STEP.matcher(t);
            if (pathStep.matches()) path = pathStep.group(1);
            if (PUT_STEP.matcher(t).matches() && path != null && spec.matchEndpoint("GET", path) != null) {
                String indent = line.substring(0, line.indexOf(t));
                out.add(indent + "* def latgaBefore = latgaHttp(latgaBaseUrl + '" + path + "').get()");
                List<String> fields = putFields(spec.matchEndpoint("PUT", path));
                if (!fields.isEmpty())
                    out.add(indent + "* def latgaPutFields = " + fields.stream().map(f -> "'" + f.replace("'", "\\'") + "'").collect(java.util.stream.Collectors.joining(", ", "[", "]")));
                restoresPut = true;
            }
            out.add(line);
            if (inBackground) {
                Matcher url = URL_STEP.matcher(t);
                if (url.matches()) urlExpression = url.group(1);
                // 放在 Background 最後一個步驟之後，才讀得到認證用的變數
                if (t.startsWith("*")) insert = out.size();
            }
        }
        if ((created.isEmpty() && !restoresPut) || insert < 0 || urlExpression == null) return script;

        List<String> steps = new ArrayList<>();
        steps.add("    * def latgaBaseUrl = " + urlExpression);
        steps.add("    * def latgaHttp = " + httpFunction(spec));
        steps.add("    * configure afterScenario = " + cleanupFunction(created));
        out.addAll(insert, steps);
        return String.join(eol, out);
    }

    private static String httpFunction(SwaggerSpec spec) {
        StringBuilder headers = new StringBuilder();
        for (ApiAuth.Scheme s : spec.authSchemes())
            if ("header".equals(s.in()))
                headers.append("if (karate.get('latgaApiKey')) h.header('").append(s.name()).append("', '").append(s.prefix()).append("' + karate.get('latgaApiKey')); ");
        return "function(u){ var h = karate.http(u); " + headers + "return h; }";
    }

    private static String cleanupFunction(Map<String, String> created) {
        StringBuilder map = new StringBuilder();
        created.forEach((path, field) -> map.append(map.length() == 0 ? "" : ", ").append("'").append(path).append("': '").append(field).append("'"));
        return "function(){ try { var latgaCreatedField = { " + map + " }; var http = karate.get('latgaHttp'); var q = karate.prevRequest; var s = karate.get('responseStatus'); "
                // 先建立再刪除：afterScenario 只看得到最後一個請求（DELETE），DELETE 沒成功時建立的那一筆要另外刪
                + "var fx = karate.get('" + FIXTURE_PATH + "'); "
                + "if (fx) { if (!(q && q.method == 'DELETE' && s >= 200 && s < 300)) http((karate.get('latgaBaseUrl') + '').replace(/\\/+$/, '') + fx).delete(); return; } "
                + "if (!q) return; var u = (q.url + '').split('?')[0]; "
                + "if (q.method == 'PUT') { var before = karate.get('latgaBefore'); "
                + "if (before && before.status >= 200 && before.status < 300 && s >= 200 && s < 300) { var body = before.body; var f = karate.get('latgaPutFields'); "
                + "if (f && body) { var o = {}; for (var i = 0; i < f.length; i++) { var v = body[f[i]]; if (v !== undefined && v !== null) o[f[i]] = v; } body = o; } "
                + "http(u).header('Content-Type', 'application/json').put(body); } return; } "
                + "if (q.method != 'POST' || !(s >= 200 && s < 300)) return; var b = karate.get('response'); "
                + "for (var k in latgaCreatedField) { if (u.endsWith(k)) { var id = b && (b[latgaCreatedField[k]] || b.id); if (id) http(u + '/' + id).delete(); } } "
                + "} catch (e) { karate.log('cleanup skipped', e); } }";
    }
}
