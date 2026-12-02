package Karate.tools;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Scenario LLM Fixer v3.5
 *
 * ============================================================================
 * v3.5（本次）：修正 Rule 0 path 寫法，與 KarataSyntaxDetector 規則一致
 *   [OK] Rule 0  統一教 LLM 用單引號嵌入式寫法 path '/prefix/<paramA>'
 *              原版 Rule 0 同時列出嵌入式和拼接式兩種「正確」寫法，
 *              但 KarataSyntaxDetector 只認嵌入式（path '/<param>'），
 *              造成 LLM 用拼接式 → Detector 報錯 → 反覆修來修去的死循環。
 *              修正後只保留嵌入式，明確禁止所有拼接式寫法。
 * ============================================================================
 */
public class ScenarioLLMFixer {

    private final ChatModel chatModel;
    private final Map<String, List<String>> examplesComments = new LinkedHashMap<>();

    public ScenarioLLMFixer(ChatModel chatModel) {
        this.chatModel = chatModel;
    }

    // ========================================================================
    // 舊版介面保留（向下相容）
    // ========================================================================

    public String fixProblematicScenarios(
            Map<String, String> correctScenarios,
            Map<String, String> errorScenarios,
            Map<String, List<String>> problemsByScenario,
            String swaggerContent,
            String background) {

        return fixProblematicScenarios(
                correctScenarios, errorScenarios,
                problemsByScenario, swaggerContent,
                background, Collections.emptyList()
        );
    }

    // ========================================================================
    // 新版介面（多接收 swaggerIssues）
    // ========================================================================

    public String fixProblematicScenarios(
            Map<String, String> correctScenarios,
            Map<String, String> errorScenarios,
            Map<String, List<String>> problemsByScenario,
            String swaggerContent,
            String background,
            List<SwaggerBasedValidator.ValidationIssue> swaggerIssues) {

        Map<String, List<String>> mergedProblems =
                mergeSwaggerIssuesIntoProblems(problemsByScenario, swaggerIssues, errorScenarios);

        extractExamplesComments(correctScenarios);
        extractExamplesComments(errorScenarios);

        Map<String, String> fixedScenarios = new LinkedHashMap<>();
        if (!errorScenarios.isEmpty()) {
            String prompt = buildFixPrompt(correctScenarios, errorScenarios, mergedProblems, swaggerContent);
            try {
                ChatResponse response = chatModel.call(new Prompt(prompt));
                String llmOutput = response.getResult().getOutput().getText();
                fixedScenarios = parseLLMFixedScenarios(llmOutput, errorScenarios);
            } catch (Exception e) {
                System.err.println("     [X] LLM 修正失敗: " + e.getMessage());
                fixedScenarios = errorScenarios;
            }
        }

        return assembleCompleteFeature(background, correctScenarios, fixedScenarios);
    }

    // ========================================================================
    // 合併 SwaggerBasedValidator 問題
    // ========================================================================

    private Map<String, List<String>> mergeSwaggerIssuesIntoProblems(
            Map<String, List<String>> problemsByScenario,
            List<SwaggerBasedValidator.ValidationIssue> swaggerIssues,
            Map<String, String> errorScenarios) {

        Map<String, List<String>> merged = new LinkedHashMap<>(problemsByScenario);

        if (swaggerIssues == null || swaggerIssues.isEmpty()) {
            return merged;
        }

        for (SwaggerBasedValidator.ValidationIssue issue : swaggerIssues) {
            String scenarioName = issue.scenarioName;
            String message      = formatSwaggerIssueMessage(issue);
            merged.computeIfAbsent(scenarioName, k -> new ArrayList<>()).add(message);
        }
        return merged;
    }

    private String formatSwaggerIssueMessage(SwaggerBasedValidator.ValidationIssue issue) {
        switch (issue.type) {
            case "URL不在Swagger中":
                return issue.description + "，請對照 Swagger 路徑定義修正 path 寫法";
            case "path語法錯誤":
                return issue.description;
            case "多餘的API Key":
                return "Swagger 未定義認證，請移除 Background 中的 def apiKey 定義";
            case "多餘的認證Header":
                return "Swagger 未定義認證，請移除 Background 中的認證 header（Authorization / X-API-Key 等）";
            default:
                return issue.description;
        }
    }

    // ========================================================================
    // 提取 / 恢復 Examples 表格欄位的註解
    // ========================================================================

    private void extractExamplesComments(Map<String, String> scenarios) {
        for (Map.Entry<String, String> entry : scenarios.entrySet()) {
            String scenarioName = entry.getKey();
            String content = entry.getValue();
            List<String> comments = new ArrayList<>();
            String[] lines = content.split("\\R");
            boolean inExamples = false;

            for (String line : lines) {
                String trimmed = line.trim();
                if (trimmed.startsWith("Examples:")) {
                    inExamples = true;
                    continue;
                }
                if (inExamples && !trimmed.isEmpty() &&
                        !trimmed.startsWith("|") && !trimmed.startsWith("#")) {
                    inExamples = false;
                }
                if (inExamples && trimmed.startsWith("|") && trimmed.contains("#")) {
                    int lastPipe = line.lastIndexOf("|");
                    int hashPos = line.indexOf("#", lastPipe);
                    if (hashPos > lastPipe) {
                        comments.add(line.substring(hashPos).trim());
                    }
                }
            }

            if (!comments.isEmpty()) {
                examplesComments.put(scenarioName, comments);
            }
        }
    }

    private String assembleCompleteFeature(
            String background,
            Map<String, String> correctScenarios,
            Map<String, String> fixedScenarios) {

        StringBuilder result = new StringBuilder();

        if (background != null && !background.trim().isEmpty()) {
            result.append(background.trim()).append("\n\n");
        }

        for (Map.Entry<String, String> entry : correctScenarios.entrySet()) {
            String content = entry.getValue();
            if (examplesComments.containsKey(entry.getKey())) {
                content = restoreExamplesComments(content, examplesComments.get(entry.getKey()));
            }
            result.append(content.trim()).append("\n\n");
        }

        for (Map.Entry<String, String> entry : fixedScenarios.entrySet()) {
            String content = entry.getValue();
            if (examplesComments.containsKey(entry.getKey())) {
                content = restoreExamplesComments(content, examplesComments.get(entry.getKey()));
            }
            result.append(content.trim()).append("\n\n");
        }

        return result.toString().trim();
    }

    private String restoreExamplesComments(String content, List<String> comments) {
        String[] lines = content.split("\\R");
        StringBuilder result = new StringBuilder();
        boolean inExamples = false;
        int commentIndex = 0;
        boolean headerPassed = false;

        for (String line : lines) {
            String trimmed = line.trim();

            if (trimmed.startsWith("Examples:")) {
                inExamples = true;
                headerPassed = false;
                result.append(line).append("\n");
                continue;
            }

            if (inExamples && !trimmed.isEmpty() &&
                    !trimmed.startsWith("|") && !trimmed.startsWith("#")) {
                inExamples = false;
            }

            if (inExamples && trimmed.startsWith("|")) {
                if (!headerPassed) {
                    headerPassed = true;
                    result.append(line).append("\n");
                } else {
                    String newLine = line;
                    int lastPipe = line.lastIndexOf("|");
                    int hashPos = line.indexOf("#", lastPipe);
                    if (hashPos > lastPipe) {
                        newLine = line.substring(0, hashPos).stripTrailing();
                    }
                    if (commentIndex < comments.size()) {
                        newLine = String.format("%-50s  %s", newLine, comments.get(commentIndex));
                        commentIndex++;
                    }
                    result.append(newLine).append("\n");
                }
            } else {
                result.append(line).append("\n");
            }
        }

        return result.toString();
    }

    // ========================================================================
    // Prompt 建構
    // ========================================================================

    private String buildFixPrompt(
            Map<String, String> correctScenarios,
            Map<String, String> errorScenarios,
            Map<String, List<String>> problemsByScenario,
            String swaggerContent) {

        StringBuilder prompt = new StringBuilder();

        // ── 注入各 errorScenario 的 Examples 原始行數，供 LLM 參考 ──────────
        prompt.append("【⚠️ 最高優先規則 0：Examples 行數與測試資料必須完整保留】\n\n");
        prompt.append("修正語法錯誤時，絕對不可減少 Examples 的資料行數，也不可刪除測試資料。\n");
        prompt.append("以下是每個需要修正的 Scenario 的原始 Examples 行數，修正後必須維持相同數量：\n");
        for (Map.Entry<String, String> entry : errorScenarios.entrySet()) {
            int rowCount = countExamplesDataRows(entry.getValue());
            if (rowCount > 0) {
                prompt.append(String.format("  - Scenario '%s'：Examples 資料行數 = %d 行，修正後必須保留 %d 行%n",
                        entry.getKey(), rowCount, rowCount));
            }
        }
        prompt.append("\n❌ 禁止因為「死碼移除」或任何其他理由刪減 Examples 的資料行數\n");
        prompt.append("❌ 禁止把 Scenario Outline 改為普通 Scenario（除非原本就是 0 行 Examples）\n");
        prompt.append("✅ 只修正語法錯誤（path 寫法、斷言方向、步驟順序），不動 Examples 的值和行數\n\n");

        prompt.append("【最高優先規則：根據等價劃分分類決定斷言方向，共三類】\n\n");
        prompt.append("等價劃分六種測試案例對應的斷言（只有三種合法寫法）：\n\n");
        prompt.append("類型 1 - 正向（名稱含 valid / positive / success）：\n");
        prompt.append("  Then match [200, 201, 202, 204] contains responseStatus\n");
        prompt.append("  - valid middle value：有效中間值\n");
        prompt.append("  - valid maximum value：有效最大邊界\n");
        prompt.append("  - valid minimum value：有效最小邊界\n\n");
        prompt.append("類型 2 - 4xx 負向（名稱含 invalid / negative / fail / below / above / not conforming）：\n");
        prompt.append("  Then match [400, 401, 402, 403, 404, 405, 422, 429] contains responseStatus\n");
        prompt.append("  - invalid above maximum：超出最大值（輸入格式錯誤，API 拒絕）\n");
        prompt.append("  - invalid below minimum：低於最小值（輸入格式錯誤，API 拒絕）\n");
        prompt.append("  - invalid not conforming：格式不符（輸入格式錯誤，API 拒絕）\n\n");
        prompt.append("類型 3 - 5xx 負向（伺服器端錯誤，名稱含 server error / 5xx）：\n");
        prompt.append("  Then match [500, 502, 503, 504] contains responseStatus\n");
        prompt.append("  - 伺服器內部錯誤，與輸入值無關\n\n");
        prompt.append("判斷規則：\n");
        prompt.append("  名稱含 invalid / error / fail -> 優先判斷為 4xx（客戶端輸入錯誤）\n");
        prompt.append("  名稱含 server error / internal error -> 判斷為 5xx\n");
        prompt.append("  不確定 4xx 還是 5xx -> 用 4xx\n\n");
        prompt.append("[X] 名稱含 invalid 的 Scenario 絕對禁止用 match [200, 201, 202, 204]\n");
        prompt.append("[X] 禁止混合（match [200, 404]）/ 部分集合（match [400, 404]）/ 單一 code（Then status 200）\n");
        prompt.append("[X] Scenario 名稱不可修改，只改步驟行和 Examples\n\n");

        prompt.append("請修正以下 Karate Scenarios 的錯誤：\n\n【錯誤摘要】\n");

        for (Map.Entry<String, List<String>> entry : problemsByScenario.entrySet()) {
            if (!entry.getValue().isEmpty()) {
                prompt.append(String.format("[X] Scenario '%s':\n", entry.getKey()));
                for (String problem : entry.getValue()) {
                    prompt.append(String.format("   - %s\n", problem));
                }
            }
        }

        if (!correctScenarios.isEmpty()) {
            prompt.append("\n【正確的 Scenario 範例】\n```karate\n");
            prompt.append(correctScenarios.values().iterator().next()).append("\n```\n");
        }

        if (swaggerContent != null && !swaggerContent.trim().isEmpty()) {
            prompt.append("\n【API 規範（Swagger）】\n```json\n");
            prompt.append(swaggerContent.substring(0, Math.min(5000, swaggerContent.length())));
            if (swaggerContent.length() > 5000) prompt.append("\n... (truncated)\n");
            prompt.append("```\n");
        }

        prompt.append("\n【請修正以下 Scenarios】\n\n");
        for (Map.Entry<String, String> entry : errorScenarios.entrySet()) {
            prompt.append(String.format("## %s\n```karate\n%s\n```\n\n",
                    entry.getKey(), entry.getValue().trim()));
        }

        prompt.append(buildFixingRules());
        prompt.append("\n【輸出要求】\n");
        prompt.append("1. Scenario 名稱一字不動，只改步驟行和 Examples\n");
        prompt.append("2. 死碼移除（⚠️ 限制：只移除真正未被引用的『欄位』，絕不減少資料行數）：\n");
        prompt.append("   - Examples 某個欄位沒有被任何步驟引用 → 只刪除該欄位這一整列（header 和值），保留其他欄位和所有資料行\n");
        prompt.append("   - 『所有欄位都未被引用』且 Examples 行數 > 0 → 不可改為普通 Scenario，改為：\n");
        prompt.append("     (a) 在 path 步驟加入 <param> 引用，或 (b) 把多餘的 Outline 欄位去掉但保留資料行\n");
        prompt.append("   - 禁止以死碼為由把 Scenario Outline 縮減為只有 1 行 Examples 或改成普通 Scenario\n");
        prompt.append("3. 根據等價劃分分類決定斷言方向（三類）：\n");
        prompt.append("   valid middle / valid maximum / valid minimum -> 正向 -> match [200, 201, 202, 204]\n");
        prompt.append("   invalid above / invalid below / invalid not conforming -> 4xx -> match [400, 401, 402, 403, 404, 405, 422, 429]\n");
        prompt.append("   server error / 伺服器端錯誤 -> 5xx -> match [500, 502, 503, 504]\n");
        prompt.append("   不確定 4xx 或 5xx -> 用 4xx\n");
        prompt.append("   不得出現任何其他形式（單一 code / 部分集合 / 混合不同類型）\n");
        prompt.append("4. 不要添加任何解釋或 markdown 標記\n");
        prompt.append("5. ✅ 最終自我檢查：對照本 prompt 開頭列出的各 Scenario 原始 Examples 行數，\n");
        prompt.append("   確認輸出的每個 Scenario 的 Examples 資料行數與原始相同，不得減少\n");

        return prompt.toString();
    }

    // ========================================================================
    // v3.5：修正規則（Rule 0 統一為嵌入式寫法）
    // ========================================================================

    private String buildFixingRules() {
        return "\n【修正規則】\n" +

                // ==============================================================
                // Rule 0：path 路徑寫法
                // [OK] v3.5 修正：統一為嵌入式，移除拼接式，與 KarataSyntaxDetector 一致
                // ==============================================================
                "0. Karate Scenario Outline 的 path 路徑參數寫法：\n" +
                "\n" +
                "   [OK] 唯一正確寫法：整條路徑用一個單引號字串，<param> 直接嵌在字串裡\n" +
                "      無參數：  Given path '/any/static/endpoint'\n" +
                "      一個參數：Given path '/prefix/<paramA>'\n" +
                "      兩個參數：Given path '/prefix/<paramA>/sub/<paramB>'\n" +
                "\n" +
                "   [X] 以下全部錯誤，會造成 GraalVM ReferenceError，HTTP 請求送不出去：\n" +
                "      path '/prefix', <paramA>                      <param> 在引號外\n" +
                "      path '/prefix', <paramA>, <paramB>             多段逗號分隔\n" +
                "      path '/prefix/' + paramA                       字串拼接\n" +
                "      path '/prefix/' + paramA + '/' + paramB        字串拼接\n" +
                "      path \"/prefix/<paramA>\"                        雙引號（應用單引號）\n" +
                "\n" +
                "   【query param / header 步驟的 <param> 格式（與 path 不同）】：\n" +
                "      字串型：And param stringParam = '<colName>'    角括號在單引號內\n" +
                "      數字型：And param numericParam = <colName>     角括號不加引號（數字不能加引號）\n" +
                "      header：And header Authorization = '<token>'  角括號在單引號內\n\n" +

                // ==============================================================
                // Rule 1：Examples 表格結構 + 死碼移除
                // ==============================================================
                "1. Examples 表格結構（含死碼偵測）：\n" +
                "\n" +
                "   【死碼偵測：每個 Examples 欄位必須被步驟行引用】\n" +
                "   判斷方法：掃描 Scenario 的所有步驟行，找出所有 <colName> 佔位符\n" +
                "   - path 步驟中：'/prefix/<colName>'  colName 被引用\n" +
                "   - param 步驟中：And param x = '<colName>'  colName 被引用\n" +
                "   - header 步驟中：And header X = '<colName>'  colName 被引用\n" +
                "    Examples 有欄位不在上述引用清單裡 = 死碼，必須刪除\n" +
                "\n" +
                "   [X] 死碼範例（placeholder/dummy 欄從未被步驟引用）：\n" +
                "      Given path '/any/no-param/endpoint'   無路徑參數\n" +
                "      Examples:\n" +
                "        | placeholder |\n" +
                "        | value       |   placeholder 從未被引用 = 死碼\n" +
                "   [OK] 修正：無參數 endpoint 用普通 Scenario，不用 Scenario Outline\n" +
                "      Scenario: Get data with valid request\n" +
                "        Given path '/any/no-param/endpoint'\n" +
                "        When method get\n" +
                "        Then match [200, 201, 202, 204] contains responseStatus\n" +
                "\n" +
                "   【每列欄位數必須等於 header 欄位數】\n" +
                "   - [X] 欄位數不足或過多都會造成 Karate 解析錯誤\n" +
                "\n" +
                "   【儲存格格式：值直接寫裸值，不加引號】\n" +
                "   - [OK] | value1 | value2 | 123 |\n" +
                "   - [X] | 'value1' | \"value2\" |  # comment |\n\n" +

                // ==============================================================
                // Rule 2：status code 斷言
                // ==============================================================
                "2. Status code 斷言（根據等價劃分六分類決定方向）：\n" +
                "\n" +
                "   正向三類（輸入有效，API 預期成功）：\n" +
                "     valid middle value     — 典型有效值\n" +
                "     valid maximum value    — 合法範圍的最大邊界\n" +
                "     valid minimum value    — 合法範圍的最小邊界\n" +
                "    唯一合法斷言：Then match [200, 201, 202, 204] contains responseStatus\n" +
                "\n" +
                "   負向（輸入無效，API 拒絕請求）：\n" +
                "     invalid above maximum / invalid below minimum / invalid not conforming\n" +
                "    唯一合法斷言（4xx）：Then match [400, 401, 402, 403, 404, 405, 422, 429] contains responseStatus\n" +
                "\n" +
                "   負向（伺服器端錯誤）：\n" +
                "    唯一合法斷言（5xx）：Then match [500, 502, 503, 504] contains responseStatus\n" +
                "\n" +
                "   [!] 不確定是 4xx 還是 5xx -> 用 4xx 全集\n" +
                "\n" +
                "   [X] 禁止任何非全集寫法：\n" +
                "      Then status 200 / Then status 400（單一 code）\n" +
                "      Then match [200] / Then match [400, 404]（部分集合）\n" +
                "      Then match [200, 400, 404]（混合正負向）\n" +
                "   [X] 禁止正向和負向共用同一 Outline\n" +
                "   [X] 禁止在 Examples 加 expectedStatus 欄位\n\n" +

                // ==============================================================
                // Rule 3：步驟順序
                // ==============================================================
                "3. 確保步驟順序：Given（前置條件） When（執行動作） Then（驗證結果）\n" +
                "   禁止在 Then 之後再加 Given / When\n\n" +

                // ==============================================================
                // Rule 4：param / body 值格式
                // ==============================================================
                "4. param / header 步驟的值格式：\n" +
                "\n" +
                "   [OK] 字串型（引號包住角括號）：And param name = '<colName>'\n" +
                "   [OK] 數字型（不加引號）：       And param count = <colName>\n" +
                "   [OK] 固定字串：                 And param format = 'json'\n" +
                "\n" +
                "   [X] Examples 儲存格不能帶引號（代入後變雙層引號造成 JS SyntaxError）：\n" +
                "      [X] | 'someValue' |  →  步驟代入後：And param x = ''someValue''\n" +
                "      [OK] | someValue   |  →  步驟代入後：And param x = 'someValue'\n\n" +

                // ==============================================================
                // Rule 5：禁止非法語法
                // ==============================================================
                "5. 禁止以下非法語法：\n" +
                "\n" +
                "   [X] Then 步驟使用 if/else\n" +
                "   [X] Examples 加 expectedStatus 欄位\n" +
                "   [X] Java 語法：new HashMap、for loop、instanceof、class\n" +
                "   [X] JS if/else 流程控制\n" +
                "   [X] karate.match() 替代 Then match\n\n" +

                // ==============================================================
                // Rule 6：Examples 空格子
                // ==============================================================
                "6. Examples 表格：禁止空格子\n" +
                "\n" +
                "   [X] 禁止空格子（path 代入空值  URL 損壞  404 或解析錯誤）：\n" +
                "      | paramA | paramB |\n" +
                "      |        | value2 |   paramA 空了  path '/prefix//value2'\n" +
                "\n" +
                "   [OK] 正確：每格填入符合等價劃分分類的實際值\n" +
                "      正向測試：填入合法範圍內的代表性值\n" +
                "      負向測試：填入會觸發 API 拒絕的具體無效值（如 -1、超長字串、格式錯誤的值）\n";
    }

    // ========================================================================
    // 輔助：計算 Scenario 內 Examples 的資料行數（不含 header 行）
    // ========================================================================

    private int countExamplesDataRows(String scenarioContent) {
        if (scenarioContent == null || scenarioContent.isEmpty()) return 0;
        String[] lines = scenarioContent.split("\\R");
        boolean inExamples = false;
        boolean headerPassed = false;
        int count = 0;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("Examples:")) {
                inExamples = true;
                headerPassed = false;
                continue;
            }
            if (inExamples) {
                if (trimmed.isEmpty() || (!trimmed.startsWith("|") && !trimmed.startsWith("#"))) {
                    inExamples = false;
                    continue;
                }
                if (trimmed.startsWith("|")) {
                    if (!headerPassed) {
                        headerPassed = true; // 第一個 | 行是 header
                    } else {
                        count++;
                    }
                }
            }
        }
        return count;
    }

    // ========================================================================
    // LLM 輸出解析
    // ========================================================================

    private Map<String, String> parseLLMFixedScenarios(String llmOutput, Map<String, String> originals) {
        Map<String, String> fixed = new LinkedHashMap<>();
        llmOutput = llmOutput.replaceAll("```karate\\s*\\n?", "")
                .replaceAll("```\\s*$", "")
                .replaceAll("^```\\s*\\n?", "")
                .replaceAll("(?m)^##\\s+.*$\\n?", "");

        String[] parts = llmOutput.split("(?=\\s*Scenario(?:\\s+Outline)?:)");
        int index = 0;
        List<String> originalNames = new ArrayList<>(originals.keySet());

        for (String part : parts) {
            String trimmed = part.trim();
            if (trimmed.isEmpty() || !trimmed.matches("(?s).*Scenario(?:\\s+Outline)?:.*")) continue;

            Pattern namePattern = Pattern.compile("Scenario(?:\\s+Outline)?:\\s*(.+)");
            Matcher nameMatcher = namePattern.matcher(trimmed);

            String scenarioName = nameMatcher.find() ? nameMatcher.group(1).trim() :
                    (index < originalNames.size() ? originalNames.get(index) : null);

            if (scenarioName != null) {
                // ── Examples 行數守衛：若 LLM 縮減了資料行數，退回原始版本 ──
                String original = originals.get(scenarioName);
                if (original != null) {
                    int origRows = countExamplesDataRows(original);
                    int fixedRows = countExamplesDataRows(trimmed);
                    if (origRows > 0 && fixedRows < origRows) {
                        System.out.printf("     [⚠ 行數守衛] Scenario '%s'：LLM 縮減了 Examples（%d → %d 行），已 fallback 回原始版本%n",
                                scenarioName, origRows, fixedRows);
                        fixed.put(scenarioName, original);
                        index++;
                        continue;
                    }
                }
                fixed.put(scenarioName, trimmed);
                index++;
            }
        }

        return fixed;
    }
}