package Karate.tools;

import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.regex.*;

/**
 * HttpProbeValidator v1.4
 *
 * v1.4 修正：
 *   Fix8  probeOne() 加 URL 預驗證：路徑段含 ''、""、引號殘留等無效值時，
 *          不送出 HTTP 請求，直接回傳 CONN_ERROR。
 *          原版這些值是合法 URI 字元，HttpClient 會送出去拿到 404（被誤判為 OK）。
 *   Fix9  extractProbeTargets：rowMap 值含 '' 或 "" 時，直接標記為 INVALID_VALUE，
 *          讓 extractProbeTargets 產生 CONN_ERROR result 而非拿到假的 404。
 */
public class HttpProbeValidator {

    private static final int CONNECT_TIMEOUT_SEC = 30;
    private static final int REQUEST_TIMEOUT_SEC = 500;
    private static final int MAX_PROBE_COUNT     = 50;

    // ════════════════════════════════════════════════════════════════════════
    // 結果物件
    // ════════════════════════════════════════════════════════════════════════

    public static class ProbeResult {
        public final String scenarioName;
        public final String method;
        public final String url;
        public final int    actualStatusCode;
        public final List<Integer>       assertedCodes;
        public final Map<String, String> rowValues;
        public final String errorMessage;
        public final boolean mismatch;

        public ProbeResult(String scenarioName, String method, String url,
                           int actualCode, List<Integer> assertedCodes,
                           String errorMsg, Map<String, String> rowValues) {
            this.scenarioName     = scenarioName;
            this.method           = method;
            this.url              = url;
            this.actualStatusCode = actualCode;
            this.assertedCodes    = Collections.unmodifiableList(new ArrayList<>(assertedCodes));
            this.errorMessage     = errorMsg;
            this.rowValues        = rowValues != null
                    ? Collections.unmodifiableMap(new LinkedHashMap<>(rowValues))
                    : Collections.emptyMap();

            if (assertedCodes.isEmpty()) {
                this.mismatch = false;
            } else {
                boolean actualMismatch = (actualCode == -1) || !assertedCodes.contains(actualCode);
                // 等價類別違規偵測：4xx+5xx 或 2xx+負向 混入同一個 match 清單
                // 即使 actualCode 剛好在清單中，混合斷言本身就是設計錯誤，必須標記為 mismatch
                boolean has4xx = assertedCodes.stream().anyMatch(c -> c >= 400 && c < 500);
                boolean has5xx = assertedCodes.stream().anyMatch(c -> c >= 500 && c < 600);
                boolean has2xx = assertedCodes.stream().anyMatch(c -> c >= 200 && c < 300);
                boolean mixedEpClass = (has4xx && has5xx)                  // 4xx+5xx 混用
                        || (has2xx && (has4xx || has5xx));      // 2xx 混入負向
                this.mismatch = actualMismatch || mixedEpClass;
            }
        }

        public ProbeResult(String scenarioName, String method, String url,
                           int actualCode, List<Integer> assertedCodes, String errorMsg) {
            this(scenarioName, method, url, actualCode, assertedCodes, errorMsg, null);
        }

        public boolean isConnectionError() { return actualStatusCode == -1; }

        @Override
        public String toString() {
            if (isConnectionError()) {
                return String.format("[CONN_ERROR] %s %s -> %s", method, url, errorMessage);
            }
            String status = mismatch
                    ? String.format("MISMATCH(actual=%d asserted=%s)", actualStatusCode, assertedCodes)
                    : String.format("OK(actual=%d)", actualStatusCode);
            return String.format("[%s] %s %s %s", status, method, url, scenarioName);
        }
    }

    public static class ProbeReport {
        public final List<ProbeResult> results;
        public final List<ProbeResult> mismatches;
        public final List<ProbeResult> connErrors;
        public final boolean networkAvailable;

        public ProbeReport(List<ProbeResult> results, boolean networkAvailable) {
            this.results          = Collections.unmodifiableList(new ArrayList<>(results));
            this.networkAvailable = networkAvailable;

            List<ProbeResult> mm = new ArrayList<>();
            List<ProbeResult> ce = new ArrayList<>();
            for (ProbeResult r : results) {
                if (r.mismatch)            mm.add(r);
                if (r.isConnectionError()) ce.add(r);
            }
            this.mismatches = Collections.unmodifiableList(mm);
            this.connErrors = Collections.unmodifiableList(ce);
        }

        public boolean hasMismatches() { return !mismatches.isEmpty(); }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 主探測方法
    // ════════════════════════════════════════════════════════════════════════

    public ProbeReport probe(String karateScript) {
        if (!isNetworkAvailable()) {
            System.out.println("  [HttpProbe] 網路不可用，跳過 HTTP 探測");
            return new ProbeReport(new ArrayList<>(), false);
        }

        String baseUrl = extractBaseUrl(karateScript);
        if (baseUrl.isEmpty()) {
            System.out.println("  [HttpProbe] 無法找到 base URL，跳過探測");
            return new ProbeReport(new ArrayList<>(), true);
        }

        // extractProbeTargets 現在回傳兩種：可探測目標 + 已知無效的 CONN_ERROR
        ProbeTargetResult targetResult = extractProbeTargets(karateScript, baseUrl);
        List<ScenarioProbeTarget> targets = targetResult.validTargets;
        List<ProbeResult> preResults = new ArrayList<>(targetResult.invalidResults);

        if (targets.isEmpty() && preResults.isEmpty()) {
            System.out.println("  [HttpProbe] 未找到可探測的端點，跳過");
            return new ProbeReport(new ArrayList<>(), true);
        }

        List<ScenarioProbeTarget> deduped = deduplicateTargets(targets);
        if (deduped.size() > MAX_PROBE_COUNT) {
            deduped = deduped.subList(0, MAX_PROBE_COUNT);
        }

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SEC))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

        List<ProbeResult> results = new ArrayList<>(preResults); // 先放已知無效的
        for (ScenarioProbeTarget target : deduped) {
            ProbeResult result = probeOne(client, target);
            results.add(result);
        }

        return new ProbeReport(results, true);
    }

    // ════════════════════════════════════════════════════════════════════════
    // ✅ 新增：單一參數值探測（供 ParameterValueQLearner 使用）
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 只針對「一個參數的一個候選值」送出真實請求，回傳狀態碼。
     * 跟 probe() 的差異：probe() 是驗證整份已生成的 Karate 腳本（含斷言比對），
     * 這個方法是給 RL 學習迴圈用的——不比對斷言，只需要真實狀態碼當 reward 的依據。
     *
     * @param baseUrl       API 的 base URL（例如 https://api.example.com）
     * @param method        HTTP method
     * @param pathTemplate  路徑模板，參數用 {paramName} 或 <paramName> 表示，
     *                      例如 "/users/{id}" 或 "/users/<id>"
     * @param paramName     要替換的參數名稱
     * @param candidateValue 這輪要測試的候選值（變異運算子產生的值，可能是 null 或空字串）
     * @return 真實狀態碼；-1 代表連線失敗或候選值本身就是不合法的 URL 格式
     *         （這本身也是有意義的訊號，不是錯誤——例如空字串候選值造成 URL 格式錯誤，
     *         RL 應該把這當成一種明確的探測結果，而不是忽略它）
     */
    public int probeSingleValue(String baseUrl, String method, String pathTemplate,
                                String paramName, String candidateValue) {
        if (!isNetworkAvailable()) return -1;
        if (baseUrl == null || baseUrl.isBlank() || pathTemplate == null) return -1;

        String safeValue = (candidateValue != null) ? candidateValue : "";
        String encodedValue;
        try {
            encodedValue = URLEncoder.encode(safeValue, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            encodedValue = safeValue;
        }

        String path = pathTemplate
                .replace("{" + paramName + "}", encodedValue)
                .replace("<" + paramName + ">", encodedValue);
        String url = baseUrl.replaceAll("/+$", "") + path;

        ScenarioProbeTarget target = new ScenarioProbeTarget();
        target.scenarioName = "RL-value-probe:" + paramName;
        target.method = method;
        target.url = url;
        target.assertedCodes = new ArrayList<>(); // 不做斷言比對，只要真實狀態碼
        target.rowValues = Collections.singletonMap(paramName, safeValue);

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SEC))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

        ProbeResult result = probeOne(client, target);
        return result.actualStatusCode;
    }

    /**
     * ✅ 新增：送出一個「已經完整組好」的 URL，回傳真實狀態碼。
     *
     * 跟 probeSingleValue() 的差異：probeSingleValue() 只知道「一個參數名稱」，
     * 遇到路徑裡有其他未替換的 {paramX} 佔位符（例如測 query 參數時，路徑本身
     * 還有 {width}/{height} 沒有值可填）時，會把佔位符原封不動送出去，
     * 導致探測結果幾乎必定是格式錯誤（這是先前版本裡的一個真實 bug）。
     *
     * 這個方法把「怎麼把所有路徑參數都填成合法值、query 參數該用哪種方式帶入」
     * 這件事交給呼叫端（KarateGeneratorGPT 有完整的參數清單，才有能力把路徑填滿），
     * HttpProbeValidator 只單純負責「送出這個完整 URL、回傳狀態碼」。
     *
     * @param method  HTTP method
     * @param fullUrl 已經完整組好、不含任何 {..}/<..> 佔位符的 URL
     * @return 真實狀態碼；-1 代表連線失敗
     */
    public int probeUrl(String method, String fullUrl) {
        if (!isNetworkAvailable()) return -1;
        if (fullUrl == null || fullUrl.isBlank()) return -1;
        if (fullUrl.contains("{") || fullUrl.contains("<")) return -1; // 保險：仍有佔位符就不送

        ScenarioProbeTarget target = new ScenarioProbeTarget();
        target.scenarioName = "RL-value-probe";
        target.method = method;
        target.url = fullUrl;
        target.assertedCodes = new ArrayList<>();
        target.rowValues = Collections.emptyMap();

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SEC))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

        ProbeResult result = probeOne(client, target);
        return result.actualStatusCode;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 單一請求執行
    // ════════════════════════════════════════════════════════════════════════

    /**
     * Fix8：發送前先驗證 URL 是否含無效路徑值。
     * 如果 URL 路徑段含有 ''、""、或其他引號殘留，直接回傳 CONN_ERROR，
     * 不送出 HTTP 請求（否則會得到假的 404）。
     */
    private ProbeResult probeOne(HttpClient client, ScenarioProbeTarget target) {
        // Fix8：URL 預驗證 - 檢查路徑段是否含引號殘留
        String invalidReason = detectInvalidUrlPath(target.url);
        if (invalidReason != null) {
            return new ProbeResult(target.scenarioName, target.method, target.url,
                    -1, target.assertedCodes, "InvalidPathValue: " + invalidReason, target.rowValues);
        }

        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(target.url))
                    .timeout(Duration.ofSeconds(REQUEST_TIMEOUT_SEC))
                    .header("Accept", "application/json");

            switch (target.method.toUpperCase()) {
                case "GET":    builder.GET(); break;
                case "DELETE": builder.DELETE(); break;
                default:
                    builder.method(target.method, HttpRequest.BodyPublishers.ofString("{}"));
                    builder.header("Content-Type", "application/json");
                    break;
            }

            HttpResponse<Void> response = client.send(
                    builder.build(), HttpResponse.BodyHandlers.discarding());

            return new ProbeResult(target.scenarioName, target.method, target.url,
                    response.statusCode(), target.assertedCodes, null, target.rowValues);

        } catch (Exception e) {
            String msg = e.getClass().getSimpleName() + ": " +
                    (e.getMessage() != null
                            ? e.getMessage().substring(0, Math.min(100, e.getMessage().length()))
                            : "unknown");
            return new ProbeResult(target.scenarioName, target.method, target.url,
                    -1, target.assertedCodes, msg, target.rowValues);
        }
    }

    /**
     * Fix8：檢查 URL 路徑是否含有無效的路徑值（引號殘留、已知無效格式）。
     * 回傳 null 表示 URL 合法；回傳非 null 字串表示不合法的原因。
     *
     * 無效情況：
     *   - 路徑段含 ''（兩個單引號）
     *   - 路徑段含 ""（兩個雙引號）
     *   - 路徑段含單引號字元 '（Karate Examples 格式殘留）
     *   - 路徑段是空字串（URL 以 // 結尾或中間有 //）
     */
    private String detectInvalidUrlPath(String url) {
        if (url == null) return "null URL";
        // 去掉 http(s)://host 部分，只看路徑
        String path = url.replaceFirst("https?://[^/]+", "");
        // 檢查引號殘留
        if (path.contains("''")) return "路徑含 ''（單引號對，空字串格式殘留）";
        if (path.contains("\"\"")) return "路徑含 \"\"（雙引號對，空字串格式殘留）";
        if (path.contains("'")) return "路徑含單引號字元";
        // 檢查連續斜線（空路徑段）
        if (path.contains("//")) return "路徑含連續斜線（空路徑段）";
        // 嘗試 URI.create 驗證
        try {
            URI.create(url);
        } catch (Exception e) {
            return "URI 解析失敗: " + e.getMessage();
        }
        return null;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 腳本解析
    // ════════════════════════════════════════════════════════════════════════

    private static class ScenarioProbeTarget {
        String scenarioName;
        String method;
        String url;
        List<Integer>       assertedCodes = new ArrayList<>();
        Map<String, String> rowValues     = new LinkedHashMap<>();
    }

    /** Fix9：extractProbeTargets 回傳兩種結果 */
    private static class ProbeTargetResult {
        List<ScenarioProbeTarget> validTargets   = new ArrayList<>();
        List<ProbeResult>         invalidResults = new ArrayList<>();
    }

    private String extractBaseUrl(String karateScript) {
        Matcher m = Pattern.compile(
                        "\\*\\s+url\\s+'([^']+)'|\\*\\s+url\\s+\"([^\"]+)\"")
                .matcher(karateScript);
        if (m.find()) {
            String url = m.group(1) != null ? m.group(1) : m.group(2);
            return url.replaceAll("/+$", "");
        }
        return "";
    }

    /**
     * Fix9：rowMap 值含 '' 或 "" 時直接產生 CONN_ERROR result，不加入 validTargets。
     */
    private ProbeTargetResult extractProbeTargets(String karateScript, String baseUrl) {
        ProbeTargetResult result = new ProbeTargetResult();

        String[]      lines         = karateScript.split("\\R");
        String        scenarioName  = "";
        String        pendingMethod = null;
        String        pathTemplate  = null;
        List<Integer> assertedCodes = new ArrayList<>();
        boolean       inOutline     = false;
        boolean       inExamples    = false;
        List<String>  headers       = new ArrayList<>();
        boolean       normalAdded   = false;

        for (String line : lines) {
            String trimmed = line.trim();

            if (trimmed.startsWith("Scenario")) {
                inOutline     = trimmed.startsWith("Scenario Outline");
                inExamples    = false;
                pendingMethod = null;
                pathTemplate  = null;
                assertedCodes = new ArrayList<>();
                headers.clear();
                normalAdded   = false;

                Matcher nm = Pattern.compile("Scenario(?:\\s+Outline)?:\\s*(.+)").matcher(trimmed);
                scenarioName = nm.find() ? nm.group(1).trim() : "Unknown";
                continue;
            }

            if (trimmed.startsWith("Examples:")) { inExamples = true; continue; }
            if (inExamples && !trimmed.isEmpty() && !trimmed.startsWith("|")) inExamples = false;

            if (inExamples && trimmed.startsWith("|")) {
                String row = trimmed.replaceAll("\\|\\s*#[^|]*$", "|");
                String[] cells = row.split("\\|");
                List<String> values = new ArrayList<>();
                for (String cell : cells) {
                    String v = cell.trim();
                    if (!v.isEmpty() && !v.startsWith("#")) values.add(v);
                }

                if (headers.isEmpty()) {
                    headers.addAll(values);
                } else {
                    if (pathTemplate == null || pendingMethod == null) continue;

                    Map<String, String> rowMap = new LinkedHashMap<>();
                    for (int j = 0; j < Math.min(headers.size(), values.size()); j++) {
                        rowMap.put(headers.get(j), values.get(j));
                    }

                    // Fix9：檢查 rowMap 值是否含無效格式
                    String invalidValue = detectInvalidRowValues(rowMap);

                    // 代入路徑參數
                    String resolved = pathTemplate;
                    for (Map.Entry<String, String> e : rowMap.entrySet()) {
                        resolved = resolved.replace("<" + e.getKey() + ">", e.getValue());
                    }
                    if (resolved.contains("<")) continue; // 有 <param> 沒代入，跳過

                    String fullUrl = baseUrl + resolved;

                    if (invalidValue != null) {
                        // Fix9：直接建立 CONN_ERROR result，不送 HTTP
                        result.invalidResults.add(new ProbeResult(
                                scenarioName, pendingMethod, fullUrl,
                                -1, new ArrayList<>(assertedCodes),
                                "InvalidPathValue: " + invalidValue, rowMap));
                    } else {
                        ScenarioProbeTarget t = new ScenarioProbeTarget();
                        t.scenarioName = scenarioName;
                        t.method       = pendingMethod;
                        t.url          = fullUrl;
                        t.assertedCodes.addAll(assertedCodes);
                        t.rowValues.putAll(rowMap);
                        result.validTargets.add(t);
                    }
                }
                continue;
            }

            Matcher mm = Pattern.compile("method\\s+(get|post|put|delete|patch)",
                    Pattern.CASE_INSENSITIVE).matcher(trimmed);
            if (mm.find()) pendingMethod = mm.group(1).toUpperCase();

            if (trimmed.matches(".*\\bpath\\b.*")) {
                String raw = extractKaratePath(trimmed, Collections.emptyMap(), inOutline);
                if (raw != null) pathTemplate = raw;
            }

            Matcher statusM = Pattern.compile("status\\s+(\\d+)").matcher(trimmed);
            if (statusM.find()) {
                try { assertedCodes.add(Integer.parseInt(statusM.group(1))); }
                catch (NumberFormatException ignored) {}
            }

            Matcher matchM = Pattern.compile(
                    "match\\s+\\[([\\d,\\s]+)\\]\\s+contains\\s+responseStatus").matcher(trimmed);
            if (matchM.find()) {
                for (String part : matchM.group(1).split(",")) {
                    try { assertedCodes.add(Integer.parseInt(part.trim())); }
                    catch (NumberFormatException ignored) {}
                }
            }

            if (!inOutline && !normalAdded && pendingMethod != null
                    && pathTemplate != null && !pathTemplate.contains("<")) {
                ScenarioProbeTarget t = new ScenarioProbeTarget();
                t.scenarioName = scenarioName;
                t.method       = pendingMethod;
                t.url          = baseUrl + pathTemplate;
                t.assertedCodes.addAll(assertedCodes);
                result.validTargets.add(t);
                normalAdded = true;
            }
        }

        // 過濾 validTargets：URL 含 < 的排除
        List<ScenarioProbeTarget> validFiltered = new ArrayList<>();
        for (ScenarioProbeTarget t : result.validTargets) {
            if (t.url != null && !t.url.isEmpty() && !t.url.contains("<")) {
                validFiltered.add(t);
            } else if (t.url != null && t.url.contains("<")) {
                System.out.println("  [HttpProbe] 跳過未解析路徑："
                        + t.scenarioName + " → " + t.url);
            }
        }
        result.validTargets = validFiltered;
        return result;
    }

    /**
     * Fix9：檢查 rowMap 中的值是否含有已知無效格式。
     * 回傳 null 表示合法；回傳描述字串表示發現問題。
     */
    private String detectInvalidRowValues(Map<String, String> rowMap) {
        for (Map.Entry<String, String> e : rowMap.entrySet()) {
            String val = e.getValue();
            if (val == null) continue;
            // '' 兩個單引號（空字串的 Karate/Excel 格式）
            if (val.equals("''")) return "欄位 " + e.getKey() + " 值為 ''（引號空字串）";
            // "" 兩個雙引號
            if (val.equals("\"\"")) return "欄位 " + e.getKey() + " 值為 \"\"（引號空字串）";
            // 含單引號
            if (val.contains("'")) return "欄位 " + e.getKey() + " 含單引號: " + val;
        }
        return null;
    }

    private String extractKaratePath(String line, Map<String, String> firstExampleRow, boolean inOutline) {
        Matcher keyM = Pattern.compile("\\bpath\\b\\s+(.+)$").matcher(line);
        if (!keyM.find()) return null;

        String   rest     = keyM.group(1).trim();
        String[] segments = rest.split(",");
        StringBuilder path = new StringBuilder();

        for (String seg : segments) {
            String s = seg.trim();
            if (s.isEmpty()) continue;
            if (s.startsWith("#")) break;

            Matcher q1 = Pattern.compile("^'([^']*)'$").matcher(s);
            if (q1.find()) { appendSegment(path, q1.group(1)); continue; }

            Matcher q2 = Pattern.compile("^\"([^\"]*)\"$").matcher(s);
            if (q2.find()) { appendSegment(path, q2.group(1)); continue; }

            Matcher pm = Pattern.compile("^<([^>]+)>$").matcher(s);
            if (pm.find()) {
                String paramName = pm.group(1);
                if (inOutline && firstExampleRow.containsKey(paramName)) {
                    appendSegment(path, firstExampleRow.get(paramName));
                } else {
                    path.append("<").append(paramName).append(">");
                }
                continue;
            }

            if (s.matches("[a-zA-Z_][a-zA-Z0-9_]*")) {
                if (inOutline && firstExampleRow.containsKey(s)) {
                    appendSegment(path, firstExampleRow.get(s));
                } else {
                    path.append("<").append(s).append(">");
                }
                continue;
            }

            appendSegment(path, s);
        }

        String result = path.toString();
        if (result.isEmpty()) return null;
        if (!result.startsWith("/")) result = "/" + result;
        return result;
    }

    private void appendSegment(StringBuilder path, String segment) {
        if (segment == null || segment.isEmpty()) return;
        if (segment.startsWith("/")) {
            path.append(segment);
        } else {
            if (path.length() > 0 && !path.toString().endsWith("/")) {
                path.append("/");
            }
            path.append(segment);
        }
    }

    private List<ScenarioProbeTarget> deduplicateTargets(List<ScenarioProbeTarget> targets) {
        Set<String> seen = new LinkedHashSet<>();
        List<ScenarioProbeTarget> result = new ArrayList<>();
        for (ScenarioProbeTarget t : targets) {
            if (seen.add(t.method + " " + t.url)) result.add(t);
        }
        return result;
    }

    private boolean isNetworkAvailable() {
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(3))
                    .build();
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://www.google.com"))
                    .method("HEAD", HttpRequest.BodyPublishers.noBody())
                    .timeout(Duration.ofSeconds(3))
                    .build();
            HttpResponse<Void> resp = client.send(req, HttpResponse.BodyHandlers.discarding());
            return resp.statusCode() < 600;
        } catch (Exception e) {
            return false;
        }
    }
}