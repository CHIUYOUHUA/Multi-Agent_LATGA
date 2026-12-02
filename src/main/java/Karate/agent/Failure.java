package Karate.agent;

import Karate.tools.KarataSyntaxDetector;
import Karate.tools.KarateExecutor;
import Karate.tools.SwaggerSpec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 給偵錯 Agent 判斷的一組失敗：同樣原因的失敗放一組，只問代表，不用整份腳本。
 *
 * @param key       組別
 * @param scenario  代表所在的 Scenario 名稱；整份腳本讀不進去時是 ScriptFindings.WHOLE
 * @param endpoint  端點，例如 POST /things；不知道是 null
 * @param error     錯誤訊息
 * @param snippet   代表所在的 Scenario 片段
 * @param request   實際送出的請求
 * @param status    實際狀態碼；沒有收到回應是 -1
 * @param response  實際回應
 * @param expected  預期，例如斷言允許的狀態碼或違反的約束
 * @param size      這一組有幾個失敗
 * @param note      被叫回來重判時的補充：用過什麼工具、哪裡還是錯的
 * @param rows      這一組是 Outline 的哪幾列（從 0 開始）；不是 Outline 或不適用就是空的
 */
public record Failure(String key, String scenario, String endpoint, String error, String snippet, String request,
                      int status, String response, String expected, int size, String note, Set<Integer> rows) {

    private static final int MAX_RESPONSE = 500;

    public Failure(String key, String scenario, String endpoint, String error, String snippet, String request,
                   int status, String response, String expected, int size, String note) {
        this(key, scenario, endpoint, error, snippet, request, status, response, expected, size, note, Set.of());
    }

    public Failure withNote(String more) {
        String merged = note == null || note.isBlank() ? more : note + "\n" + more;
        return new Failure(key, scenario, endpoint, error, snippet, request, status, response, expected, size, merged, rows);
    }

    /** 問題種類：語法和 Swagger 檢查的錯誤訊息開頭。 */
    String type() {
        if (error == null) return "";
        int i = error.indexOf('：');
        return i < 0 ? error : error.substring(0, i);
    }

    boolean wholeScript() {
        return ScriptFindings.WHOLE.equals(scenario);
    }

    /** 證據只能來自這些內容。 */
    String evidenceText() {
        return (error == null ? "" : error) + (response == null ? "" : response) + (snippet == null ? "" : snippet);
    }

    /** Agent 看得到的全部資料。 */
    String promptText() {
        StringBuilder sb = new StringBuilder();
        sb.append("Scenario：").append(scenario).append('\n');
        if (endpoint != null) sb.append("端點：").append(endpoint).append('\n');
        if (size > 1) sb.append("同類失敗：").append(size).append(" 個\n");
        if (expected != null && !expected.isBlank()) sb.append("預期：").append(expected).append('\n');
        if (request != null && !request.isBlank()) sb.append("實際請求：").append(request).append('\n');
        if (status >= 0) sb.append("實際狀態碼：").append(status).append('\n');
        if (response != null && !response.isBlank()) sb.append("實際回應：").append(response).append('\n');
        if (error != null && !error.isBlank()) sb.append("錯誤：").append(error).append('\n');
        if (snippet != null && !snippet.isBlank()) sb.append("片段：\n").append(snippet).append('\n');
        if (note != null && !note.isBlank()) sb.append("補充：").append(note).append('\n');
        return sb.toString();
    }

    /** A 線：語法檢查和 Swagger 比對找到的問題，一個 Scenario 的同類問題放一組。 */
    public static List<Failure> fromSyntax(String script, List<KarataSyntaxDetector.Problem> problems) {
        Map<String, List<KarataSyntaxDetector.Problem>> groups = new LinkedHashMap<>();
        for (KarataSyntaxDetector.Problem p : problems) {
            if (ScriptFindings.recordOnly(p.type)) continue;
            groups.computeIfAbsent(p.scenarioName + "|" + p.type, k -> new ArrayList<>()).add(p);
        }
        List<Failure> out = new ArrayList<>();
        groups.forEach((key, list) -> {
            KarataSyntaxDetector.Problem p = list.get(0);
            String snippet = ScriptFindings.BACKGROUND.equals(p.scenarioName) ? ScriptBlocks.parse(script).head() : ScriptBlocks.get(script, p.scenarioName);
            out.add(new Failure(key, p.scenarioName, null, p.type + "：" + p.description, snippet, null, -1, null, null, list.size(), null));
        });
        return out;
    }

    /** A 線：整份腳本 Karate 讀不進去。 */
    public static Failure wholeScript(List<String> parseErrors) {
        return new Failure(ScriptFindings.WHOLE, ScriptFindings.WHOLE, null, String.join("\n", parseErrors), null, null, -1, null, null, parseErrors.size(), null);
    }

    /** 合併線：Karate 實跑的失敗，依端點和錯誤特徵分組。 */
    public static List<Failure> fromRun(String script, List<KarateExecutor.ScenarioRecord> records, SwaggerSpec spec) {
        Map<String, List<KarateExecutor.ScenarioRecord>> groups = new LinkedHashMap<>();
        for (KarateExecutor.ScenarioRecord r : records) {
            if (r.isPassed() || r.isSkipped()) continue;
            groups.computeIfAbsent(r.getName() + "|" + r.getActualStatus() + "|" + signature(r), k -> new ArrayList<>()).add(r);
        }
        List<Failure> out = new ArrayList<>();
        groups.forEach((key, list) -> out.add(of(script, key, list, spec)));
        return out;
    }

    private static Failure of(String script, String key, List<KarateExecutor.ScenarioRecord> list, SwaggerSpec spec) {
        KarateExecutor.ScenarioRecord r = list.get(0);
        List<KarateExecutor.HttpCallRecord> calls = r.getCalls();
        KarateExecutor.HttpCallRecord last = calls.isEmpty() ? null : calls.get(calls.size() - 1);
        String endpoint = null;
        String request = null;
        String response = null;
        if (last != null) {
            request = last.getMethod() + " " + last.getUrl() + (last.getRequestBody() == null ? "" : " body=" + last.getRequestBody());
            response = last.getResponseBody();
            if (response != null && response.length() > MAX_RESPONSE) response = response.substring(0, MAX_RESPONSE) + "...";
            if (spec != null) {
                String path = last.getUrl().replaceFirst("^https?://[^/]+", "").split("\\?")[0];
                SwaggerSpec.Endpoint ep = spec.matchEndpoint(last.getMethod(), path);
                if (ep != null) endpoint = ep.key;
            }
        }
        Integer status = r.getActualStatus();
        Set<Integer> rows = new LinkedHashSet<>();
        for (KarateExecutor.ScenarioRecord x : list) if (x.getExampleIndex() >= 0) rows.add(x.getExampleIndex());
        return new Failure(key, r.getName(), endpoint, r.getErrorMessage(), ScriptBlocks.get(script, r.getName()), request,
                status == null ? -1 : status, response, "斷言允許的狀態碼：" + r.getAssertedStatusCodes(), list.size(), null, rows);
    }

    /** 回應內容去掉數字和 id 才能分組：同一個錯誤訊息只差在 id 也算同類。 */
    private static String signature(KarateExecutor.ScenarioRecord r) {
        List<KarateExecutor.HttpCallRecord> calls = r.getCalls();
        String body = calls.isEmpty() ? r.getErrorType() : calls.get(calls.size() - 1).getResponseBody();
        if (body == null) return "";
        String s = body.replaceAll("\\d+", "#");
        return s.length() > 80 ? s.substring(0, 80) : s;
    }
}
