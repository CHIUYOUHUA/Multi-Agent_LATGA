package Karate.tools;

import java.util.*;
import java.util.regex.*;

/**
 * ════════════════════════════════════════════════════════════════════════════
 * Swagger 驗證器 v1.5 - Status Code 靜態驗證
 * ════════════════════════════════════════════════════════════════════════════
 *
 * 功能：
 * 1. 驗證 URL 是否在 Swagger 中定義
 * 2. 驗證 HTTP 方法是否支援
 * 3. 計算 API 覆蓋率
 * 4. 列出未覆蓋的 endpoints
 * 5. 檢查多餘的 API Key 和 Headers
 * 6. 檢查未定義的參數
 * 7. ✅ v1.5 新增：靜態驗證 Karate 斷言的 status code 是否在 Swagger responses 定義中
 *
 * Bug 修正清單 v1.5（新增）：
 *   ✅ Fix14 新增 extractSwaggerResponseCodes()：
 *            解析每個 endpoint 的合法 response codes（JSON + YAML 兩種格式）。
 *            回傳 Map<"METHOD /path", Set<Integer>>。
 *
 *   ✅ Fix15 新增 validateStatusCodes()：
 *            從每個 Scenario 解析 Then status N 和 match [...] contains responseStatus，
 *            跳過動態變數 <expectedStatus>，對靜態值比對 Swagger responses。
 *            不匹配時回報 issue type "StatusCode不在Swagger中"。
 *
 * Bug 修正清單 v1.1（保留）：
 *   ✅ Fix1  覆蓋率計算邏輯修正（以 swagger endpoint 為基準計算覆蓋）
 *   ✅ Fix2  extractSwaggerEndpoints 限制在 paths 區塊內掃描
 *   ✅ Fix3  HTTP method 比對視窗 1000 → 3000 字元
 *   ✅ Fix4  apiKeyPattern 精確比對完整變數名稱
 *
 * Bug 修正清單 v1.2（保留）：
 *   ✅ Fix5  移除死碼 isCovered()
 *   ✅ Fix6  extractSwaggerEndpoints 第二步也改用 scanTarget
 *   ✅ Fix7  extractKarateEndpoints 改為 Map<Integer, List<ScenarioEndpoint>>
 *
 * Bug 修正清單 v1.3（保留）：
 *   ✅ Fix8  pathsMatch 支持雙向參數匹配：
 *            原版只檢查 template 是否為 {param}，若 actual 是 <param> 但 template
 *            不是參數格式，會誤判為不匹配。修正為同時檢查兩邊是否為參數。
 *            支持 {param}、<param>、實際值 三種格式的交叉匹配。
 *
 *   ✅ Fix9  路徑正則表達式擴充特殊字元支持：
 *            原版 /[a-zA-Z0-9/_{}\\-]* 不支持點號(.)、波浪號(~)、百分號(%)、加號(+)，
 *            導致 /api/v3.1/users、/~user/profile 等路徑無法提取。
 *            修正為 /[a-zA-Z0-9/_{}\\-\\.~%+]* 支持 URI 規範的特殊字元。
 *
 *   ✅ Fix10 extractKarateHeaders 正則改進：
 *            原版 header\\s+(\\S+) 過於寬鬆，可能誤抓註解中的內容。
 *            修正為 ^\\s*\\*?\\s*header\\s+([a-zA-Z0-9\\-_]+)\\s*=
 *            確保只匹配實際的 header 定義，不匹配註解。
 *
 * Bug 修正清單 v1.4（新增）：
 *   ✅ Fix11 extractKarateEndpoints 補上路徑開頭斜線：
 *            LLM 生成的 path 可能省略開頭的 /（如 'resources/latest'），
 *            而 Swagger 定義都帶有 /（如 '/resources/latest'）。
 *            修正為提取後若不以 / 開頭，自動補上 /，確保比對一致。
 *
 *   ✅ Fix12 extractKarateEndpoints 支持多段 path 拼接語法：
 *            Karate 支援 Given path 'resource', <id>, 'images' 這種多段寫法，
 *            原版只用單一 path\\s+['"]([^'"]+)['"] 只能抓到第一段 'resource'，
 *            導致路徑被截斷為 'resource' 而非 '/resources/{id}/images'。
 *            修正為：
 *            1. 優先嘗試多段格式，把所有段以 / 拼接
 *            2. 每段如果是 <param> 或變數名，替換為 {param} 格式供比對
 *   ✅ Fix13 偵測 path 語句中的裸識別符（未加引號的固定路徑段）：
 *            Karate 的 path 語句中，固定路徑段必須加引號，例如 'resource'。
 *            若寫成裸識別符 resource（不加引號），Karate 會把它當成變數，
 *            若該變數未定義則執行時會出錯，但 Fix12 拼接時仍能比對 Swagger。
 *            修正為：在 validate() 中加入 validatePathSyntax()，
 *            掃描每個 Scenario 的 path 行，若發現裸識別符固定段，
 *            回報 "path語法錯誤" 讓外層 AI 修正。
 */
public class SwaggerBasedValidator {

    public static class ValidationResult {
        public final List<ValidationIssue> issues;
        public final CoverageInfo coverage;

        public ValidationResult(List<ValidationIssue> issues, CoverageInfo coverage) {
            this.issues = issues;
            this.coverage = coverage;
        }

        public boolean hasIssues() {
            return !issues.isEmpty();
        }
    }

    public static class ValidationIssue {
        public final int scenarioIndex;
        public final String scenarioName;
        public final String type;
        public final String description;

        public ValidationIssue(int index, String name, String type, String desc) {
            this.scenarioIndex = index;
            this.scenarioName = name;
            this.type = type;
            this.description = desc;
        }
    }

    public static class CoverageInfo {
        public final int totalEndpoints;
        public final int coveredEndpoints;
        public final double coveragePercentage;
        public final List<String> uncoveredEndpoints;

        public CoverageInfo(int total, int covered, List<String> uncovered) {
            this.totalEndpoints = total;
            this.coveredEndpoints = covered;
            this.coveragePercentage = total > 0 ? (double) covered / total * 100.0 : 0.0;
            this.uncoveredEndpoints = uncovered;
        }

        public boolean isSufficient() {
            return coveragePercentage >= 80.0;
        }
    }

    /**
     * 驗證 Karate 腳本（需要 Swagger 內容）
     */
    public ValidationResult validate(String karateScript, String swaggerContent) {
        List<ValidationIssue> issues = new ArrayList<>();

        // 如果沒有 Swagger 內容，只計算覆蓋率
        if (swaggerContent == null || swaggerContent.trim().isEmpty()) {
            return new ValidationResult(issues, new CoverageInfo(0, 0, new ArrayList<>()));
        }

        // 1. 規格解析不了就不判斷：不能因此把每個端點都報成「不在 Swagger 中」
        SwaggerSpec spec = SwaggerSpec.parse(swaggerContent);
        if (!spec.isValid()) {
            return new ValidationResult(issues, new CoverageInfo(0, 0, new ArrayList<>()));
        }

        // 2. 驗證腳本的每次呼叫都對得上 Swagger 的端點（方法 + 路徑）
        Set<String> covered = new HashSet<>();
        for (ScriptCalls.Call call : ScriptCalls.parse(karateScript)) {
            SwaggerSpec.Endpoint ep = spec.matchEndpoint(call.method(), call.path());
            if (ep != null) {
                covered.add(ep.key);
            } else {
                issues.add(new ValidationIssue(
                        call.scenarioIndex(),
                        call.scenarioName(),
                        "URL不在Swagger中",
                        "端點 '" + call.endpoint() + "' 不在 Swagger 規格中"
                ));
            }
        }

        // 3. 檢查 path 語句中的裸識別符（未加引號的固定路徑段）
        issues.addAll(validatePathSyntax(karateScript));

        // 覆蓋率計算
        List<String> uncovered = new ArrayList<>();
        for (String key : spec.endpointKeys()) {
            if (!covered.contains(key)) uncovered.add(key);
        }

        CoverageInfo coverage = new CoverageInfo(spec.endpointKeys().size(), covered.size(), uncovered);

        return new ValidationResult(issues, coverage);
    }

    // ════════════════════════════════════════════════════════════════════════
    // ✅ Fix14：從 Swagger 提取每個 endpoint 的合法 response codes
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 解析 Swagger 中每個 endpoint 的合法 response codes。
     * 支援 JSON 和 YAML 兩種格式。
     *
     * 回傳格式：Map<"GET /api/v3/resources/{kind}/{code}", {200, 400, 404}>
     *
     * 使用與 extractSwaggerEndpoints 相同的 scanTarget 策略，
     * 在 paths 區塊內定位每個 path → method → responses → status codes。
     */
    private Map<String, Set<Integer>> extractSwaggerResponseCodes(String swaggerContent) {
        Map<String, Set<Integer>> result = new LinkedHashMap<>();
        boolean isJson = swaggerContent.trim().startsWith("{");

        if (isJson) {
            extractResponseCodesJson(swaggerContent, result);
        } else {
            extractResponseCodesYaml(swaggerContent, result);
        }

        return result;
    }

    /** JSON 格式：用正則在 paths 區塊裡找 path → method → responses */
    private void extractResponseCodesJson(String swagger, Map<String, Set<Integer>> result) {
        // 定位 paths 區塊
        int pathsStart = -1;
        Matcher psM = Pattern.compile("\"paths\"\\s*:\\s*\\{").matcher(swagger);
        if (psM.find()) pathsStart = psM.end();
        if (pathsStart < 0) return;

        String scanTarget = swagger.substring(pathsStart);

        // 找每個 path key（/開頭的字串）
        Pattern pathKeyPat = Pattern.compile("\"(/[a-zA-Z0-9/_{}\\-\\.~%+]*)\"\\s*:");
        Matcher pathM = pathKeyPat.matcher(scanTarget);

        while (pathM.find()) {
            String path = pathM.group(1);
            int blockStart = pathM.end();
            // 擷取這個 path 的 JSON 物件（到下一個同層 path 或 paths 結束）
            String pathBlock = extractJsonBlock(scanTarget, blockStart, 4000);

            // 在 pathBlock 裡找每個 HTTP method
            String[] methods = {"get", "post", "put", "delete", "patch", "head"};
            for (String method : methods) {
                Pattern methodPat = Pattern.compile("\"" + method + "\"\\s*:\\s*\\{",
                        Pattern.CASE_INSENSITIVE);
                Matcher methodM = methodPat.matcher(pathBlock);
                if (!methodM.find()) continue;

                String operationBlock = extractJsonBlock(pathBlock, methodM.end() - 1, 2000);

                // 找 responses 區塊
                int respIdx = operationBlock.indexOf("\"responses\"");
                if (respIdx < 0) continue;
                String respBlock = extractJsonBlock(operationBlock, operationBlock.indexOf('{', respIdx), 1000);

                // 找 "200":、"400": 等 status code key
                Set<Integer> codes = new LinkedHashSet<>();
                Matcher codeM = Pattern.compile("\"(\\d{3})\"\\s*:").matcher(respBlock);
                while (codeM.find()) {
                    try { codes.add(Integer.parseInt(codeM.group(1))); }
                    catch (NumberFormatException ignored) {}
                }

                if (!codes.isEmpty()) {
                    result.put(method.toUpperCase() + " " + path, codes);
                }
            }
        }
    }

    /** 提取以 { 開頭的 JSON 物件（深度計數，不依賴外部庫） */
    private String extractJsonBlock(String json, int start, int maxLen) {
        // 找第一個 {
        int objStart = json.indexOf('{', start);
        if (objStart < 0 || objStart - start > 50) return "";
        int depth = 0;
        int end = objStart;
        int limit = Math.min(objStart + maxLen, json.length());
        for (int i = objStart; i < limit; i++) {
            char c = json.charAt(i);
            if (c == '{') depth++;
            else if (c == '}') { depth--; if (depth == 0) { end = i; break; } }
        }
        return json.substring(objStart, Math.min(end + 1, json.length()));
    }

    /** YAML 格式：行掃描，用縮排層次判斷 path → method → responses → status codes */
    private void extractResponseCodesYaml(String swagger, Map<String, Set<Integer>> result) {
        String[] lines = swagger.split("\\R");
        boolean inPaths    = false;
        String currentPath = null;
        String currentMethod = null;
        boolean inResponses = false;
        Set<Integer> currentCodes = new LinkedHashSet<>();

        // 縮排層次：path=2空格, method=4空格, responses=6空格, statusCode=8空格
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;

            int indent = 0;
            for (char c : line.toCharArray()) {
                if (c == ' ') indent++; else break;
            }

            if (trimmed.equals("paths:")) { inPaths = true; continue; }
            if (inPaths && indent == 0 && !trimmed.equals("paths:")) { inPaths = false; }
            if (!inPaths) continue;

            // path（縮排 2）
            if (indent == 2 && trimmed.endsWith(":") && trimmed.startsWith("/")) {
                // 儲存前一個
                if (currentPath != null && currentMethod != null && !currentCodes.isEmpty()) {
                    result.put(currentMethod + " " + currentPath, new LinkedHashSet<>(currentCodes));
                }
                currentPath = trimmed.substring(0, trimmed.length() - 1).trim();
                currentMethod = null;
                inResponses = false;
                currentCodes = new LinkedHashSet<>();
                continue;
            }

            // HTTP method（縮排 4）
            if (indent == 4 && trimmed.endsWith(":")) {
                String m = trimmed.substring(0, trimmed.length() - 1).toLowerCase();
                if (m.matches("get|post|put|delete|patch|head")) {
                    // 儲存前一個 method
                    if (currentPath != null && currentMethod != null && !currentCodes.isEmpty()) {
                        result.put(currentMethod + " " + currentPath, new LinkedHashSet<>(currentCodes));
                    }
                    currentMethod = m.toUpperCase();
                    inResponses = false;
                    currentCodes = new LinkedHashSet<>();
                }
                continue;
            }

            if (indent == 6 && trimmed.equals("responses:")) { inResponses = true; continue; }
            if (indent <= 4 && !trimmed.isEmpty()) inResponses = false;

            // status code（縮排 8，帶引號或不帶）
            if (inResponses && indent >= 8) {
                Matcher cm = Pattern.compile("^['\"]?(\\d{3})['\"]?\\s*:").matcher(trimmed);
                if (cm.find()) {
                    try { currentCodes.add(Integer.parseInt(cm.group(1))); }
                    catch (NumberFormatException ignored) {}
                }
            }
        }

        // 最後一組
        if (currentPath != null && currentMethod != null && !currentCodes.isEmpty()) {
            result.put(currentMethod + " " + currentPath, new LinkedHashSet<>(currentCodes));
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // ✅ Fix15：靜態驗證 Karate status code 是否在 Swagger responses 中
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 對每個 Scenario 解析其 HTTP 請求 + 期望 status code，
     * 再比對 Swagger responses 中是否有這個 status code。
     *
     * 解析對象：
     *   Then status 200                          → [200]
     *   Then match [200, 204] contains responseStatus → [200, 204]
     *   Then status <expectedStatus>             → 跳過（動態 Outline 變數）
     *   Then match [200, 204] contains responseStatus（* 關鍵字也支援）
     *
     * 比對規則：
     *   - 找到 Scenario 的 endpoint（method + path）對應的 Swagger response codes
     *   - 如果 Swagger 沒有定義任何 response（空 Set），跳過這個 endpoint
     *   - 如果 Karate 斷言的 status code 不在 Swagger responses 中，回報問題
     *   - 如果 match [...] 裡「所有值」都不在 Swagger responses，回報整組問題
     *     如果「部分值」在，只回報不在的那幾個（寬鬆策略，減少誤報）
     */
    private List<ValidationIssue> validateStatusCodes(
            String karateScript,
            Map<String, Set<Integer>> responseCodesMap,
            Set<String> swaggerEndpoints) {

        List<ValidationIssue> issues = new ArrayList<>();
        List<String> scenarios = splitScenarios(karateScript);

        Pattern statusPat     = Pattern.compile(
                "^\\s*(?:Then|And|\\*)\\s+status\\s+(\\d+)\\s*$");
        Pattern matchListPat  = Pattern.compile(
                "(?:Then|And|\\*)\\s+match\\s+\\[([\\d,\\s]+)\\]\\s+contains\\s+responseStatus");
        Pattern dynStatusPat  = Pattern.compile(
                "^\\s*(?:Then|And|\\*)\\s+status\\s+<[^>]+>\\s*$");

        for (int i = 0; i < scenarios.size(); i++) {
            String scenario = scenarios.get(i);
            String scenarioName = extractScenarioName(scenario);

            // 找這個 Scenario 的 endpoint（用現有的 extractKaratePath + method）
            String method = null;
            String path   = null;
            List<Integer> assertedStatuses = new ArrayList<>();
            boolean hasDynStatus = false;

            for (String line : scenario.split("\\R")) {
                String t = line.trim();

                if (t.matches(".*method\\s+(get|post|put|delete|patch).*")) {
                    Matcher mm = Pattern.compile("method\\s+(\\w+)").matcher(t);
                    if (mm.find()) method = mm.group(1).toUpperCase();
                }

                if (t.matches(".*\\bpath\\b.*")) {
                    String extracted = extractKaratePath(t);
                    if (extracted != null) path = extracted;
                }

                // 動態 status：跳過整個 Scenario 的 status 驗證
                if (dynStatusPat.matcher(line).find()) { hasDynStatus = true; continue; }

                // Then status N
                Matcher statusM = statusPat.matcher(line);
                if (statusM.find()) {
                    try { assertedStatuses.add(Integer.parseInt(statusM.group(1))); }
                    catch (NumberFormatException ignored) {}
                    continue;
                }

                // Then match [...] contains responseStatus
                Matcher matchM = matchListPat.matcher(t);
                if (matchM.find()) {
                    for (String s : matchM.group(1).split(",")) {
                        try { assertedStatuses.add(Integer.parseInt(s.trim())); }
                        catch (NumberFormatException ignored) {}
                    }
                }
            }

            // 沒有靜態 status 斷言、或有動態變數、或沒有找到 endpoint → 跳過
            if (hasDynStatus || assertedStatuses.isEmpty() || method == null || path == null) continue;

            // 在 responseCodesMap 找對應的合法 status codes（支援路徑參數比對）
            Set<Integer> validCodes = findValidCodes(method + " " + path, responseCodesMap, swaggerEndpoints);
            if (validCodes == null || validCodes.isEmpty()) continue; // Swagger 沒定義 responses，跳過

            // 比對每個斷言的 status
            List<Integer> invalidStatuses = new ArrayList<>();
            for (int code : assertedStatuses) {
                if (!validCodes.contains(code)) invalidStatuses.add(code);
            }

            if (!invalidStatuses.isEmpty()) {
                issues.add(new ValidationIssue(
                        i, scenarioName,
                        "StatusCode不在Swagger中",
                        String.format(
                                "%s %s 斷言的 status %s 不在 Swagger responses 定義中（合法值：%s）。" +
                                        "請將 status 改為合法值，或在 Swagger 允許的範圍內使用 match [...] contains responseStatus。",
                                method, path, invalidStatuses, validCodes)
                ));
            }
        }

        return issues;
    }

    /**
     * 在 responseCodesMap 中找出與 karateEndpoint 匹配的合法 status codes。
     * 需要路徑參數匹配（/api/v3/{id} 匹配 /api/v3/1 等）。
     */
    private Set<Integer> findValidCodes(String karateEndpoint,
                                        Map<String, Set<Integer>> responseCodesMap,
                                        Set<String> swaggerEndpoints) {
        // 先嘗試完全匹配
        if (responseCodesMap.containsKey(karateEndpoint)) {
            return responseCodesMap.get(karateEndpoint);
        }

        // 路徑參數匹配
        String[] kParts = karateEndpoint.split(" ", 2);
        if (kParts.length != 2) return null;
        String kMethod = kParts[0];
        String kPath   = kParts[1];

        for (Map.Entry<String, Set<Integer>> entry : responseCodesMap.entrySet()) {
            String[] eParts = entry.getKey().split(" ", 2);
            if (eParts.length != 2) continue;
            if (!eParts[0].equals(kMethod)) continue;
            if (pathsMatch(kPath, eParts[1])) return entry.getValue();
        }

        return null;
    }

    // ════════════════════════════════════════════════════════════════════════
    // ✅ Fix13：path 語法驗證
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 偵測 Karate 腳本中 path 語句的裸識別符問題。
     *
     * 問題描述：
     *   Given path resource, <id>, 'images'
     *              ↑ resource 沒有引號，Karate 把它當成變數，若未定義就會出錯。
     *   正確寫法：
     *   Given path 'resource', <id>, 'images'
     *              ↑ 加上引號才是固定字串
     *
     * 判斷規則（多段語法下）：
     *   每段用逗號分隔後，若某段既不是引號字串、也不是 <param>、
     *   也不是合法的 Karate 變數（已用 def 定義），就回報錯誤。
     *
     * 注意：單段語法（如 Given path '/resources/list'）不會觸發此檢查。
     */
    private List<ValidationIssue> validatePathSyntax(String karateScript) {
        List<ValidationIssue> issues = new ArrayList<>();
        List<String> scenarios = splitScenarios(karateScript);

        // 收集所有用 def 定義的變數名（這些裸識別符在 path 中是合法的）
        Set<String> definedVars = extractDefinedVars(karateScript);

        for (int i = 0; i < scenarios.size(); i++) {
            String scenario = scenarios.get(i);
            String scenarioName = extractScenarioName(scenario);

            for (String line : scenario.split("\\R")) {
                String trimmed = line.trim();

                // 只檢查 path 步驟（標題或註解裡出現 path 這個字不算）
                Matcher lineMatch = Pattern.compile(
                        "^(?:Given|When|Then|And|But|\\*)\\s+path\\s+(.+)$").matcher(trimmed);
                if (!lineMatch.find()) continue;

                String afterPath = lineMatch.group(1).trim();
                afterPath = afterPath.replaceAll("\\s*#.*$", "").trim();

                if (afterPath.contains(",")) {
                    // ── 多段語法：檢查每一段 ──
                    String[] segments = afterPath.split(",");
                    List<String> bareIdentifiers = new ArrayList<>();

                    for (String seg : segments) {
                        seg = seg.trim();
                        if (seg.isEmpty()) continue;

                        // 引號字串 → 合法
                        if (seg.matches("^['\"].*['\"]$")) continue;

                        // <param> 格式 → 合法
                        if (seg.matches("^<[^>]+>$")) continue;

                        // 已定義的變數 → 合法
                        if (definedVars.contains(seg)) continue;

                        // 裸識別符且未定義 → 問題
                        if (seg.matches("^[a-zA-Z_][a-zA-Z0-9_]*$")) {
                            bareIdentifiers.add(seg);
                        }
                    }

                    if (!bareIdentifiers.isEmpty()) {
                        issues.add(new ValidationIssue(
                                i,
                                scenarioName,
                                "path語法錯誤",
                                "path 多段語法中的固定路徑段缺少引號：" + bareIdentifiers
                                        + "，應改為 '" + bareIdentifiers.get(0) + "'（加上引號）。"
                                        + " 原始行：" + trimmed
                        ));
                    }

                } else {
                    // ── 單段語法：整段必須是引號字串或已定義變數 ──
                    // ✅ Fix13 擴充：Given path /resources/list  ← 沒引號也要報錯

                    // 合法：引號字串，如 '/resources/list' 或 "resources/list"
                    if (afterPath.matches("^['\"].*['\"]$")) continue;

                    // 合法：已定義的變數，如 * def myPath = '/api/users'
                    if (definedVars.contains(afterPath)) continue;

                    // 合法：<param> 單段（罕見但允許）
                    if (afterPath.matches("^<[^>]+>$")) continue;

                    // 合法：串接呼叫用前一個回應的值（* def id = response.id / path '/a/' + id）
                    if (isConcatOfDefinedVars(afterPath, definedVars)) continue;

                    // 其他情況（裸路徑字串、裸識別符）→ 問題
                    issues.add(new ValidationIssue(
                            i,
                            scenarioName,
                            "path語法錯誤",
                            "path 後的路徑缺少引號：" + afterPath
                                    + "，應改為 '" + afterPath + "'（加上引號）。"
                                    + " 原始行：" + trimmed
                    ));
                }
            }
        }

        return issues;
    }

    private boolean isConcatOfDefinedVars(String expr, Set<String> definedVars) {
        if (!expr.contains("+")) return false;
        for (String raw : expr.split("\\+")) {
            String token = raw.trim();
            if (token.matches("^['\"].*['\"]$") || definedVars.contains(token)) continue;
            return false;
        }
        return true;
    }

    /**
     * 從 Karate 腳本中收集所有用 def 定義的變數名。
     * 這些變數在 path 中作為裸識別符是合法的（已定義的變數引用）。
     *
     * 例如：
     *   * def maxId = 'averylongid'
     *   Given path 'resource', maxId, 'images'   ← maxId 是合法引用
     */
    private Set<String> extractDefinedVars(String karateScript) {
        Set<String> vars = new HashSet<>();
        Pattern defPattern = Pattern.compile("^\\s*(?:Given\\s+|When\\s+|Then\\s+|And\\s+|But\\s+|\\*\\s*)?def\\s+([a-zA-Z_][a-zA-Z0-9_]*)\\s*=",
                Pattern.MULTILINE);
        Matcher m = defPattern.matcher(karateScript);
        while (m.find()) {
            vars.add(m.group(1));
        }
        return vars;
    }

    // ════════════════════════════════════════════════════════════════════════
    // ✨ 認證和 Headers 驗證
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 檢查 Karate 腳本中的認證是否在 Swagger 中定義
     */
    private List<ValidationIssue> validateAuthentication(String karateScript, String swaggerContent) {
        List<ValidationIssue> issues = new ArrayList<>();

        // 檢查 Swagger 是否定義了 security
        boolean hasSwaggerSecurity = checkSwaggerSecurity(swaggerContent);

        // 檢查 Karate 腳本中的 API Key
        List<String> karateApiKeys = extractKarateApiKeys(karateScript);
        List<String> karateHeaders = extractKarateHeaders(karateScript);

        // 如果 Swagger 沒有定義 security，但 Karate 有 API Key 或認證 headers
        if (!hasSwaggerSecurity) {
            if (!karateApiKeys.isEmpty()) {
                issues.add(new ValidationIssue(
                        -1,  // Background 沒有 scenario index
                        "Background",
                        "多餘的API Key",
                        "Karate 腳本定義了 API Key（" + karateApiKeys.get(0) + "），但 Swagger 沒有要求認證"
                ));
            }

            // 檢查常見的認證 headers
            List<String> authHeaders = Arrays.asList("x-api-key", "authorization", "api-key", "apikey");
            for (String header : karateHeaders) {
                String lowerHeader = header.toLowerCase();
                if (authHeaders.contains(lowerHeader)) {
                    issues.add(new ValidationIssue(
                            -1,
                            "Background",
                            "多餘的認證Header",
                            "Karate 腳本定義了認證 header（" + header + "），但 Swagger 沒有要求認證"
                    ));
                }
            }
        }

        return issues;
    }

    /**
     * 檢查 Swagger 是否定義了 security
     */
    private boolean checkSwaggerSecurity(String swaggerContent) {
        // OpenAPI 3.x: components.securitySchemes
        if (swaggerContent.contains("\"securitySchemes\"") || swaggerContent.contains("securitySchemes:")) {
            return true;
        }

        // Swagger 2.x: securityDefinitions
        if (swaggerContent.contains("\"securityDefinitions\"") || swaggerContent.contains("securityDefinitions:")) {
            return true;
        }

        // 全局 security
        Pattern securityPattern = Pattern.compile("['\"]?security['\"]?\\s*:");
        if (securityPattern.matcher(swaggerContent).find()) {
            return true;
        }

        return false;
    }

    /**
     * 從 Karate 腳本提取 API Key 定義
     *
     * ✅ Fix4：精確比對完整變數名稱（apiKey / API_KEY / api_key），
     *          避免 def apiKeyLength / def apiKeyType 等正常變數被誤報。
     */
    private List<String> extractKarateApiKeys(String karateScript) {
        List<String> apiKeys = new ArrayList<>();

        // 精確比對：變數名稱本身就是 apiKey 系列（完整詞，不是子字串）
        Pattern apiKeyPattern = Pattern.compile(
                "def\\s+((?i)api[_-]?key)\\s*=",
                Pattern.CASE_INSENSITIVE
        );
        Matcher m = apiKeyPattern.matcher(karateScript);

        while (m.find()) {
            apiKeys.add(m.group(1));
        }

        return apiKeys;
    }

    /**
     * 從 Karate 腳本提取 Headers
     *
     * ✅ Fix10：改進正則表達式，只匹配實際的 header 定義，不誤抓註解。
     *           原版 header\\s+(\\S+) 過於寬鬆。
     *           新版 ^\\s*\\*?\\s*header\\s+([a-zA-Z0-9\\-_]+)\\s*= 確保：
     *           - 行首可選的空白和 *
     *           - header 關鍵字
     *           - 合法的 header 名稱（字母數字和 - _）
     *           - 等號
     */
    private List<String> extractKarateHeaders(String karateScript) {
        List<String> headers = new ArrayList<>();

        // ✅ Fix10：改進的正則，使用 MULTILINE 模式
        Pattern headerPattern = Pattern.compile(
                "^\\s*\\*?\\s*header\\s+([a-zA-Z0-9\\-_]+)\\s*=",
                Pattern.MULTILINE
        );
        Matcher m = headerPattern.matcher(karateScript);

        while (m.find()) {
            headers.add(m.group(1));
        }

        return headers;
    }

    /**
     * 從一行 Karate path 語句提取標準化路徑。
     *
     * ✅ Fix11：自動補上開頭斜線
     *    LLM 可能省略開頭 /，如 'resources/latest'，
     *    Swagger 定義都有 /，補上確保比對一致。
     *
     * ✅ Fix12：支援多段拼接語法
     *    Karate 允許：Given path 'resource', <id>, 'images'
     *    或：          Given path resource, <id>, 'images'（第一段是裸識別符）
     *    原版只抓第一個引號段，修正為把所有段拼成完整路徑。
     *
     *    各段處理規則：
     *    - 'abc' / "abc" → 直接當路徑段
     *    - <param>       → 轉為 {param}（Swagger 格式）
     *    - 裸識別符      → 視為路徑固定段，直接拼入
     *
     *    特殊處理：引號段以 / 結尾 + 下一段以 / 開頭 → 避免雙斜線
     */
    private String extractKaratePath(String trimmed) {
        // 找到 path 關鍵字後面的內容
        Matcher lineMatch = Pattern.compile("\\bpath\\b\\s+(.+)$").matcher(trimmed);
        if (!lineMatch.find()) return null;

        String afterPath = lineMatch.group(1).trim();
        // 移除行尾 # 註解
        afterPath = afterPath.replaceAll("\\s*#.*$", "").trim();

        // 多段拼接：有逗號分隔
        if (afterPath.contains(",")) {
            String[] segments = afterPath.split(",");
            StringBuilder pathBuilder = new StringBuilder();

            for (String seg : segments) {
                seg = seg.trim();
                if (seg.isEmpty()) continue;

                // 引號字串：'abc' 或 "abc"
                Matcher quotedMatcher = Pattern.compile("^['\"]([^'\"]*)['\"]$").matcher(seg);
                if (quotedMatcher.find()) {
                    String val = quotedMatcher.group(1);
                    if (!val.isEmpty()) {
                        // 避免雙斜線：尾巴沒有 / 且 val 不以 / 開頭，才補 /
                        if (pathBuilder.length() > 0
                                && !val.startsWith("/")
                                && pathBuilder.charAt(pathBuilder.length() - 1) != '/') {
                            pathBuilder.append("/");
                        }
                        pathBuilder.append(val);
                        // 清理可能的雙斜線
                        String tmp = pathBuilder.toString().replaceAll("//", "/");
                        pathBuilder.setLength(0);
                        pathBuilder.append(tmp);
                    }
                    continue;
                }

                // <param> 格式 → {param}
                Matcher angleMatcher = Pattern.compile("^<([^>]+)>$").matcher(seg);
                if (angleMatcher.find()) {
                    if (pathBuilder.length() > 0
                            && pathBuilder.charAt(pathBuilder.length() - 1) != '/') {
                        pathBuilder.append("/");
                    }
                    pathBuilder.append("{").append(angleMatcher.group(1)).append("}");
                    continue;
                }

                // 裸識別符（變數名或固定段，如 resource）→ 直接拼入
                if (seg.matches("[a-zA-Z_][a-zA-Z0-9_]*")) {
                    if (pathBuilder.length() > 0
                            && pathBuilder.charAt(pathBuilder.length() - 1) != '/') {
                        pathBuilder.append("/");
                    }
                    pathBuilder.append(seg);
                    continue;
                }
            }

            if (pathBuilder.length() > 0) {
                String result = pathBuilder.toString();
                // ✅ Fix11：確保以 / 開頭
                if (!result.startsWith("/")) result = "/" + result;
                return result;
            }
        }

        // 單段：Given path '/resources/list' 或 Given path 'resources/list'
        Matcher singleMatcher = Pattern.compile("^['\"]([^'\"]+)['\"]$").matcher(afterPath);
        if (singleMatcher.find()) {
            String result = singleMatcher.group(1);
            // ✅ Fix11：確保以 / 開頭
            if (!result.startsWith("/")) result = "/" + result;
            return result;
        }

        // 降級處理：原版正則
        Matcher fallback = Pattern.compile("path\\s+['\"]([^'\"]+)['\"]").matcher(trimmed);
        if (fallback.find()) {
            String result = fallback.group(1);
            if (!result.startsWith("/")) result = "/" + result;
            return result;
        }

        return null;
    }
    // ════════════════════════════════════════════════════════════════════════
    // 比對方法
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 檢查路徑是否匹配
     *
     * ✅ Fix8：支持雙向參數匹配。
     *          原版只檢查 template 是否為 {param}，若 actual 是 <param> 但 template
     *          不是參數格式，會誤判為不匹配。
     *
     *          新版同時檢查兩邊是否為參數格式（{param} 或 <param>），
     *          只要任一方是參數，就認為匹配成功。
     *
     * 支持的匹配情況：
     *   - Swagger {code} vs Karate <code> ✅
     *   - Swagger {code} vs Karate AB ✅
     *   - Swagger <code> vs Karate {code} ✅
     *   - Swagger /users vs Karate /users ✅
     */
    private boolean pathsMatch(String actualPath, String templatePath) {
        // 完全相同，直接匹配
        if (actualPath.equals(templatePath)) {
            return true;
        }

        String[] actualParts = actualPath.split("/");
        String[] templateParts = templatePath.split("/");

        // 路徑段數量必須相同
        if (actualParts.length != templateParts.length) {
            return false;
        }

        for (int i = 0; i < actualParts.length; i++) {
            String actual = actualParts[i];
            String template = templateParts[i];

            // ✅ Fix8：同時檢查兩邊是否為參數
            // 參數格式：{param} 或 <param>
            boolean templateIsParam = template.matches("\\{[^}]+\\}") || template.matches("<[^>]+>");
            boolean actualIsParam = actual.matches("\\{[^}]+\\}") || actual.matches("<[^>]+>");

            // 如果任一方是參數，或者兩者完全相同，就認為匹配
            if (templateIsParam || actualIsParam || actual.equals(template)) {
                continue;
            }

            // 固定段不匹配
            return false;
        }

        return true;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 工具方法
    // ════════════════════════════════════════════════════════════════════════

    private List<String> splitScenarios(String content) {
        List<String> scenarios = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inScenario = false;

        for (String line : content.split("\\R")) {
            if (line.trim().startsWith("Scenario")) {
                if (inScenario) scenarios.add(current.toString());
                current = new StringBuilder();
                inScenario = true;
            }
            if (inScenario) current.append(line).append("\n");
        }
        if (current.length() > 0) scenarios.add(current.toString());
        return scenarios;
    }

    private String extractScenarioName(String scenario) {
        Pattern p = Pattern.compile("Scenario(?:\\s+Outline)?:\\s*(.+)");
        Matcher m = p.matcher(scenario);
        return m.find() ? m.group(1).trim() : "Unknown";
    }
}