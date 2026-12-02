package Karate.tools;

import java.net.URLEncoder;
import java.util.*;
import java.util.regex.*;

/**
 * DeterministicUrlResolver v1.0
 *
 * ════════════════════════════════════════════════════════════════════════════
 * 設計原則：URL 的每一個部分（base URL、路徑的靜態片段）都應該從 Swagger
 * 解析出來，用程式碼直接算好、直接寫進 Karate 腳本，而不是讓 LLM 自己憑格式
 * 規則手刻。這個原則不只適用於 Background 的 base URL，也適用於每個 Scenario
 * 的 `Given path` 行——LLM 只需要負責參數「值」該怎麼填（交給
 * SwaggerConstraintAnalyzer / ParameterValueQLearner 決定），不需要、也不該
 * 自己決定路徑的靜態結構長什麼樣。
 *
 * 這支類別集中負責所有「答案在 Swagger 裡已經確定、不該讓 LLM 猜」的 URL 相關邏輯：
 *   1. 從 Swagger 解析 base URL（取代原本散落在 KarateGeneratorGPT 裡的邏輯）
 *   2. 確保 Background 裡的 base URL 正確（不只是「沒有就補」，而是「有錯就修正」）
 *   3. 組出探測用的完整 URL（供 RL 分支的真實請求使用）
 *   4. 修正每個 Scenario 裡 `Given path` 行的靜態片段，讓它跟 Swagger 定義的
 *      路徑結構一致，同時保留 LLM 寫的 `<paramName>` 佔位符（讓 Examples 表格
 *      替換機制照常運作，這支類別只修正「結構」，不接管參數值本身）
 *
 * KarateGeneratorGPT 只需要在組 prompt 前 / 存檔前呼叫這裡的方法即可，
 * 不需要自己再維護一份 URL 解析邏輯。
 * ════════════════════════════════════════════════════════════════════════════
 */
public class DeterministicUrlResolver {

    // ════════════════════════════════════════════════════════════════════════
    // 1. Base URL 解析
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 從 Swagger 內容解析 base URL。
     * 支援 OpenAPI 3 的 "servers" 陣列（JSON/YAML），以及 Swagger 2 的
     * "host"+"basePath"+"schemes"。解析不到時回傳空字串，呼叫端要能處理
     * 「無法解析、退回舊行為」的情況，而不是假設一定拿得到值。
     */
    public String extractBaseUrl(String swaggerContent) {
        if (swaggerContent == null || swaggerContent.isBlank()) return "";

        Matcher openApi3JsonM = Pattern.compile(
                "\"servers\"\\s*:\\s*\\[\\s*\\{[^}]*\"url\"\\s*:\\s*\"([^\"]+)\"").matcher(swaggerContent);
        if (openApi3JsonM.find()) return openApi3JsonM.group(1).replaceAll("/+$", "");

        Matcher openApi3YamlM = Pattern.compile(
                "servers\\s*:\\s*\\n\\s*-\\s*url\\s*:\\s*(https?://\\S+)").matcher(swaggerContent);
        if (openApi3YamlM.find()) return openApi3YamlM.group(1).trim().replaceAll("/+$", "");

        Matcher hostM = Pattern.compile("\"host\"\\s*:\\s*\"([^\"]+)\"").matcher(swaggerContent);
        if (hostM.find()) {
            Matcher schemeM = Pattern.compile("\"schemes\"\\s*:\\s*\\[\\s*\"([^\"]+)\"").matcher(swaggerContent);
            Matcher basePathM = Pattern.compile("\"basePath\"\\s*:\\s*\"([^\"]+)\"").matcher(swaggerContent);
            String scheme = schemeM.find() ? schemeM.group(1) : "https";
            String basePath = basePathM.find() ? basePathM.group(1) : "";
            return scheme + "://" + hostM.group(1) + basePath;
        }
        return "";
    }

    // ════════════════════════════════════════════════════════════════════════
    // 2. Background 修正（不只「沒有就補」，而是「有錯就修正」）
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 確保 Karate 腳本的 Background 裡的 base URL 跟 Swagger 解析出來的一致。
     *   - 完全沒有 Background → 注入一個新的
     *   - 有 Background 但 base URL 跟 Swagger 不一致（LLM 自己編的、或重組時遺失）
     *     → 直接覆蓋成正確的值
     *   - 已經一致 → 原樣不動
     */
    public String ensureCorrectBackground(String featureContent, String correctBaseUrl) {
        if (correctBaseUrl == null || correctBaseUrl.isBlank()) {
            return featureContent; // 沒有可信的 base URL 可用，不動內容，避免注入空值
        }

        Matcher existingM = Pattern.compile("Background:\\s*\\n\\s*\\*\\s*url\\s*'([^']*)'")
                .matcher(featureContent);

        if (existingM.find()) {
            String existingUrl = existingM.group(1);
            if (existingUrl.equals(correctBaseUrl)) {
                return featureContent; // 已經是正確的，不動
            }
            // 有 Background 但 URL 不對（LLM 自己編的，或跟 Swagger 對不上）→ 直接覆蓋
            return featureContent.substring(0, existingM.start(1))
                    + correctBaseUrl
                    + featureContent.substring(existingM.end(1));
        }

        if (featureContent.contains("Background:")) {
            // 有 Background 區塊但抓不到 * url 這行，格式跟預期不符，不強行插入避免破壞結構
            return featureContent;
        }

        // 完全沒有 Background → 注入新的
        String backgroundBlock = "\n  Background:\n    * url '" + correctBaseUrl + "'\n";
        return featureContent.replaceFirst("(Feature:[^\n]*\n)", "$1" + backgroundBlock);
    }

    // ════════════════════════════════════════════════════════════════════════
    // 3. 探測用完整 URL（供 RL 分支的真實請求使用）
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 組出「完整、可送出」的探測用 URL。
     * 所有路徑參數都會先填入安全預設值，測試中的參數（不論 path 或 query）
     * 再用候選值覆蓋，確保不會出現 {width} 這種模板佔位符原封不動送出去的情況。
     *
     * @param pathDefaults    這個端點所有 path 參數的安全預設值（key=參數名稱）
     * @param testParamName   這輪要測試的參數名稱
     * @param candidateValue  這輪要測試的候選值
     * @param testParamIsPath 這個參數是不是 path 參數（false 代表 query 參數）
     * @return 完整 URL；組不出合法 URL（模板裡還有未解析的佔位符）時回傳 null
     */
    public String buildProbeUrl(String baseUrl, String pathTemplate, Map<String, String> pathDefaults,
                                String testParamName, String candidateValue, boolean testParamIsPath) {
        if (baseUrl == null || baseUrl.isBlank() || pathTemplate == null) return null;

        String path = pathTemplate;
        for (Map.Entry<String, String> entry : pathDefaults.entrySet()) {
            String value = entry.getKey().equals(testParamName) && testParamIsPath
                    ? safeEncode(candidateValue)
                    : safeEncode(entry.getValue());
            path = path.replace("{" + entry.getKey() + "}", value)
                    .replace("<" + entry.getKey() + ">", value);
        }

        // 路徑模板裡如果還有沒被替換掉的 {..} 佔位符，代表這個參數不在已知清單裡，
        // 這種情況下不送出探測（避免把 {xxx} 原封不動送出去造成假陽性）
        if (path.contains("{") || path.contains("<")) return null;

        String url = baseUrl.replaceAll("/+$", "") + path;
        if (!testParamIsPath) {
            String sep = url.contains("?") ? "&" : "?";
            url = url + sep + testParamName + "=" + safeEncode(candidateValue);
        }
        return url;
    }

    public String safeEncode(String value) {
        String safeValue = (value != null) ? value : "";
        try {
            return URLEncoder.encode(safeValue, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return safeValue;
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 4. 修正每個 Scenario 的 `Given path` 靜態片段
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 掃描整份 Karate 腳本，把每個 Scenario 裡 `Given path '...'` 的路徑，
     * 對照 Swagger 定義的端點清單，修正靜態片段（例如 LLM 把 `/v2/list`
     * 誤寫成 `/list` 或 `/v2listing` 這種結構性錯誤）。
     *
     * 只修正「靜態片段」，不動 LLM 寫的 `<paramName>` 佔位符——那些是
     * Karate Examples 表格替換機制要用的，交給 SwaggerConstraintAnalyzer /
     * ParameterValueQLearner 決定值，這支方法不碰值本身。
     *
     * 比對策略：用「片段數量 + 非參數片段完全相同」來配對某個 Given path 行
     * 屬於哪個 Swagger 操作；配對不到的（片段數不同，代表結構差太多，
     * 無法安全判斷對應哪個端點）就跳過不動，避免誤改。
     */
    public String fixPathLinesInScript(String featureContent,
                                       List<ApiOperationExtractor.ApiOperation> operations) {
        if (operations == null || operations.isEmpty()) return featureContent;

        Pattern pathLineM = Pattern.compile("(Given\\s+path\\s+')([^']+)(')");
        StringBuilder result = new StringBuilder();
        int lastEnd = 0;

        Matcher m = pathLineM.matcher(featureContent);
        while (m.find()) {
            String writtenPath = m.group(2);
            String correctedPath = correctPathAgainstSwagger(writtenPath, operations);

            result.append(featureContent, lastEnd, m.start(2));
            result.append(correctedPath);
            lastEnd = m.end(2);

            if (!correctedPath.equals(writtenPath)) {
                System.out.println("   [PathFix] '" + writtenPath + "' → '" + correctedPath + "'");
            }
        }
        result.append(featureContent.substring(lastEnd));
        return result.toString();
    }

    /**
     * 找出跟 writtenPath 片段數相同的 Swagger 操作，把非參數片段修正成 Swagger 的版本，
     * 參數片段（{..}/<..>）維持 LLM 原本寫的佔位符名稱不變。
     * 找不到片段數相同的操作就原樣返回，不亂猜。
     */
    private String correctPathAgainstSwagger(String writtenPath,
                                             List<ApiOperationExtractor.ApiOperation> operations) {
        String[] writtenParts = splitPath(writtenPath);

        for (ApiOperationExtractor.ApiOperation op : operations) {
            String[] swaggerParts = splitPath(op.getPath());
            if (swaggerParts.length != writtenParts.length) continue;

            boolean staticPartsMatch = true;
            for (int i = 0; i < swaggerParts.length; i++) {
                boolean swaggerIsParam = isParamSegment(swaggerParts[i]);
                boolean writtenIsParam = isParamSegment(writtenParts[i]);
                if (swaggerIsParam != writtenIsParam) {
                    staticPartsMatch = false;
                    break;
                }
                if (!swaggerIsParam && !swaggerParts[i].equals(writtenParts[i])) {
                    staticPartsMatch = false;
                    break;
                }
            }
            if (!staticPartsMatch) continue;

            // 找到結構相符的操作，用 Swagger 的靜態片段組回去，參數片段保留 LLM 原本寫的
            StringBuilder corrected = new StringBuilder();
            for (int i = 0; i < swaggerParts.length; i++) {
                corrected.append("/");
                corrected.append(isParamSegment(swaggerParts[i]) ? writtenParts[i] : swaggerParts[i]);
            }
            return corrected.toString();
        }

        return writtenPath; // 找不到片段數相符的操作，不亂改，維持原樣
    }

    private String[] splitPath(String path) {
        if (path == null) return new String[0];
        String trimmed = path.startsWith("/") ? path.substring(1) : path;
        if (trimmed.isEmpty()) return new String[0];
        return trimmed.split("/");
    }

    private boolean isParamSegment(String segment) {
        return segment.matches("\\{[^}]+\\}") || segment.matches("<[^>]+>");
    }
}