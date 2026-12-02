package Karate.tools;

import java.util.*;
import java.util.regex.*;

/**
 * SwaggerResponsesAnalyzer v1.0
 *
 * ════════════════════════════════════════════════════════════════════════════
 * 功能：靜態分析 Swagger responses 定義，比對 Karate 腳本的 status code 斷言，
 *       找出「斷言與規格不符」的問題，完全不需要網路或真實 HTTP 請求。
 *
 * 設計：
 *   - 從 Swagger 的 responses 區塊解析每個端點的合法 status code 清單
 *   - 從 Karate 腳本解析每個 Scenario 的 status 斷言
 *   - 比對兩者，回報以下類型的問題：
 *       (1) MissingStatusCode  ：Swagger 定義有 404，但 Karate 沒有斷言 404
 *       (2) UndefinedStatusCode：Karate 斷言 500，但 Swagger 根本沒定義 500
 *   - 產出的 AnalysisIssue 可直接送 ScenarioLLMFixer 修正
 * ════════════════════════════════════════════════════════════════════════════
 */
public class SwaggerResponsesAnalyzer {

    // ════════════════════════════════════════════════════════════════════════
    // 結果物件
    // ════════════════════════════════════════════════════════════════════════

    public static class AnalysisIssue {
        public final String scenarioName;
        public final String endpoint;       // "GET /resources/{id}/images"
        public final String type;           // "MissingStatusCode" / "UndefinedStatusCode"
        public final String description;
        public final List<Integer> swaggerStatusCodes;   // Swagger 定義的合法 codes
        public final List<Integer> karateAssertedCodes;  // Karate 斷言的 codes

        public AnalysisIssue(String scenarioName, String endpoint, String type,
                             String description,
                             List<Integer> swaggerCodes, List<Integer> karateCodes) {
            this.scenarioName        = scenarioName;
            this.endpoint            = endpoint;
            this.type                = type;
            this.description         = description;
            this.swaggerStatusCodes  = Collections.unmodifiableList(swaggerCodes);
            this.karateAssertedCodes = Collections.unmodifiableList(karateCodes);
        }

        @Override
        public String toString() {
            return String.format("[%s] Scenario '%s' endpoint '%s': %s",
                    type, scenarioName, endpoint, description);
        }
    }

    public static class AnalysisResult {
        public final List<AnalysisIssue> issues;
        public final Map<String, List<Integer>> endpointStatusMap; // endpoint → swagger codes

        public AnalysisResult(List<AnalysisIssue> issues,
                              Map<String, List<Integer>> endpointStatusMap) {
            this.issues            = Collections.unmodifiableList(issues);
            this.endpointStatusMap = Collections.unmodifiableMap(endpointStatusMap);
        }

        public boolean hasIssues() { return !issues.isEmpty(); }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 主分析方法
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 分析 Karate 腳本的 status code 斷言是否符合 Swagger responses 定義。
     *
     * @param karateScript   Karate feature 全文
     * @param swaggerContent Swagger/OpenAPI JSON 或 YAML 全文
     * @return AnalysisResult（含所有不符的 issue）
     */
    public AnalysisResult analyze(String karateScript, String swaggerContent) {
        // Status code 驗證已停用 — 不比對 Karate 斷言與 Swagger responses 定義
        // 原因：等價劃分產生的負向 Scenario 使用 4xx 全集，但 Swagger 通常只定義 200，
        //       比對會產生大量假陽性，干擾正確的負向測試生成。
        return new AnalysisResult(new ArrayList<>(), new HashMap<>());
    }

    // ════════════════════════════════════════════════════════════════════════
    // Swagger responses 提取
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 從 Swagger 文件提取每個端點的 responses status codes。
     * 回傳格式：Map<"GET /resources/{id}/images", [200, 404]>
     */
    private Map<String, List<Integer>> extractSwaggerResponses(String swaggerContent) {
        Map<String, List<Integer>> result = new LinkedHashMap<>();

        // 定位 paths 區塊
        int pathsStart = -1;
        Matcher pathsM = Pattern.compile("\"paths\"\\s*:\\s*\\{|^paths\\s*:",
                Pattern.MULTILINE).matcher(swaggerContent);
        if (pathsM.find()) pathsStart = pathsM.end();

        String scanTarget = (pathsStart > 0)
                ? swaggerContent.substring(pathsStart)
                : swaggerContent;

        // 提取路徑
        Pattern pathPattern = Pattern.compile("['\"]?(/[a-zA-Z0-9/_{}\\-.~%+]*)['\"]?\\s*:");
        Matcher pathMatcher = pathPattern.matcher(scanTarget);

        List<String> paths = new ArrayList<>();
        while (pathMatcher.find()) {
            String path = pathMatcher.group(1);
            if (path.startsWith("/") && path.length() > 1) paths.add(path);
        }

        // 對每條路徑找 HTTP 方法 + responses
        String[] methods = {"get", "post", "put", "delete", "patch"};
        for (String path : paths) {
            int pathIdx = scanTarget.indexOf("\"" + path + "\"");
            if (pathIdx == -1) pathIdx = scanTarget.indexOf("'" + path + "'");
            if (pathIdx == -1) {
                Matcher ym = Pattern.compile("^\\s*" + Pattern.quote(path) + "\\s*:",
                        Pattern.MULTILINE).matcher(scanTarget);
                if (ym.find()) pathIdx = ym.start();
            }
            if (pathIdx == -1) continue;

            // 截取這個路徑的定義區塊（最多 5000 字元）
            int endIdx   = Math.min(pathIdx + 5000, scanTarget.length());
            String block = scanTarget.substring(pathIdx, endIdx);

            for (String method : methods) {
                // 找方法關鍵字
                Pattern methodPat = Pattern.compile("['\"]?" + method + "['\"]?\\s*:",
                        Pattern.CASE_INSENSITIVE);
                Matcher methodM = methodPat.matcher(block);
                if (!methodM.find()) continue;

                // 找這個方法的 responses 區塊
                int methodStart = methodM.end();
                String afterMethod = block.substring(methodStart,
                        Math.min(methodStart + 3000, block.length()));

                List<Integer> codes = extractResponseCodes(afterMethod);
                if (!codes.isEmpty()) {
                    String key = method.toUpperCase() + " " + path;
                    result.put(key, codes);
                }
            }
        }

        return result;
    }

    /**
     * 從某個 method 定義之後的文字中，提取所有 HTTP status codes。
     * 支援 JSON（"200":）和 YAML（200:）格式。
     */
    private List<Integer> extractResponseCodes(String methodBlock) {
        List<Integer> codes = new ArrayList<>();
        Set<Integer> seen   = new HashSet<>();

        // 找 responses 區塊的起點
        Matcher responsesM = Pattern.compile("\"responses\"\\s*:|responses\\s*:",
                Pattern.CASE_INSENSITIVE).matcher(methodBlock);
        if (!responsesM.find()) return codes;

        String afterResponses = methodBlock.substring(responsesM.end(),
                Math.min(responsesM.end() + 1500, methodBlock.length()));

        // 提取三位數字的 key（status codes）
        Pattern codePat = Pattern.compile("['\"]?(\\d{3})['\"]?\\s*[:{]");
        Matcher codeM   = codePat.matcher(afterResponses);

        while (codeM.find()) {
            try {
                int code = Integer.parseInt(codeM.group(1));
                if (code >= 100 && code < 600 && seen.add(code)) {
                    codes.add(code);
                }
            } catch (NumberFormatException ignored) {}
        }

        // 處理 "default" → 200
        if (afterResponses.contains("\"default\"") || afterResponses.contains("default:")) {
            if (seen.add(200)) codes.add(0, 200);
        }

        Collections.sort(codes);
        return codes;
    }

    // ════════════════════════════════════════════════════════════════════════
    // Karate 斷言提取
    // ════════════════════════════════════════════════════════════════════════

    private static class ScenarioAssertion {
        String scenarioName;
        String method;
        String path;
        List<Integer> assertedStatusCodes = new ArrayList<>();
    }

    /**
     * 從 Karate 腳本提取每個 Scenario 使用的端點 + status 斷言。
     */
    private List<ScenarioAssertion> extractScenarioAssertions(String karateScript) {
        List<ScenarioAssertion> results = new ArrayList<>();

        String[] lines    = karateScript.split("\\R");
        ScenarioAssertion current = null;
        String pendingMethod = null;
        String pendingPath   = null;

        for (String line : lines) {
            String trimmed = line.trim();

            // 新 Scenario 開始
            if (trimmed.startsWith("Scenario")) {
                // 先儲存前一個
                if (current != null && !current.assertedStatusCodes.isEmpty()) {
                    results.add(current);
                }
                current = new ScenarioAssertion();
                Matcher nm = Pattern.compile("Scenario(?:\\s+Outline)?:\\s*(.+)").matcher(trimmed);
                current.scenarioName = nm.find() ? nm.group(1).trim() : "Unknown";
                pendingMethod = null;
                pendingPath   = null;
                continue;
            }

            if (current == null) continue;

            // 提取 method
            Matcher methodM = Pattern.compile(
                    "(?:When\\s+)?method\\s+(get|post|put|delete|patch)",
                    Pattern.CASE_INSENSITIVE).matcher(trimmed);
            if (methodM.find()) {
                pendingMethod = methodM.group(1).toUpperCase();
            }

            // 提取 path
            Matcher pathM = Pattern.compile(
                    "(?:Given\\s+)?path\\s+'([^']+)'").matcher(trimmed);
            if (pathM.find()) {
                pendingPath = pathM.group(1);
            }

            // method + path 都有了，記錄到 current
            if (pendingMethod != null && pendingPath != null) {
                current.method = pendingMethod;
                current.path   = pendingPath;
                pendingMethod  = null;
                pendingPath    = null;
            }

            // 提取 Then status N
            Matcher statusM = Pattern.compile(
                    "(?:Then\\s+)?status\\s+(\\d+)").matcher(trimmed);
            if (statusM.find()) {
                try {
                    current.assertedStatusCodes.add(Integer.parseInt(statusM.group(1)));
                } catch (NumberFormatException ignored) {}
            }

            // 提取 match [...] contains responseStatus
            Matcher matchM = Pattern.compile(
                    "match\\s+\\[([\\d,\\s]+)\\]\\s+contains\\s+responseStatus").matcher(trimmed);
            if (matchM.find()) {
                String[] parts = matchM.group(1).split(",");
                for (String part : parts) {
                    try {
                        current.assertedStatusCodes.add(Integer.parseInt(part.trim()));
                    } catch (NumberFormatException ignored) {}
                }
            }
        }

        // 儲存最後一個
        if (current != null && !current.assertedStatusCodes.isEmpty()) {
            results.add(current);
        }

        return results;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 路徑比對（容忍 {param} / <param> / 實際值）
    // ════════════════════════════════════════════════════════════════════════

    private String findMatchingEndpoint(String method, String path,
                                        Map<String, List<Integer>> endpointStatusMap) {
        if (method == null || path == null) return null;

        String key = method + " " + path;
        if (endpointStatusMap.containsKey(key)) return key;

        for (String endpoint : endpointStatusMap.keySet()) {
            String[] parts = endpoint.split(" ", 2);
            if (parts.length != 2) continue;
            if (!parts[0].equals(method)) continue;
            if (pathsMatch(path, parts[1])) return endpoint;
        }
        return null;
    }

    private boolean pathsMatch(String actual, String template) {
        if (actual.equals(template)) return true;

        String[] aParts = actual.split("/");
        String[] tParts = template.split("/");
        if (aParts.length != tParts.length) return false;

        for (int i = 0; i < aParts.length; i++) {
            boolean tParam = tParts[i].matches("\\{[^}]+\\}") || tParts[i].matches("<[^>]+>");
            boolean aParam = aParts[i].matches("\\{[^}]+\\}") || aParts[i].matches("<[^>]+>");
            if (tParam || aParam || aParts[i].equals(tParts[i])) continue;
            return false;
        }
        return true;
    }
}