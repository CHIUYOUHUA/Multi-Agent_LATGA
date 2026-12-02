package Karate.tools;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Enhanced Karate 內容提取器
 * 負責從 AI 回應或文本中提取有效的 Karate Feature 內容
 * 支援質量保證系統處理後的混合格式內容
 */
public class KarateContentExtractor {

    /**
     * 提取結果封裝類
     */
    public static class ExtractionResult {
        private final List<KarateFeature> features;
        private final boolean success;
        private final String message;
        private final List<String> warnings; //  新增警告訊息

        public ExtractionResult(List<KarateFeature> features, boolean success, String message) {
            this(features, success, message, new ArrayList<>());
        }

        public ExtractionResult(List<KarateFeature> features, boolean success, String message, List<String> warnings) {
            this.features = features != null ? features : new ArrayList<>();
            this.success = success;
            this.message = message;
            this.warnings = warnings != null ? warnings : new ArrayList<>();
        }

        public List<KarateFeature> getFeatures() { return features; }
        public boolean isSuccess() { return success; }
        public String getMessage() { return message; }
        public int getFeatureCount() { return features.size(); }
        public List<String> getWarnings() { return warnings; } // 
        public boolean hasWarnings() { return !warnings.isEmpty(); } // 
    }

    /**
     * Karate Feature 封裝類
     */
    public static class KarateFeature {
        private final String content;
        private final String featureName;
        private final String cleanFileName;
        private final boolean wasContentCleaned; //  是否經過內容清理

        public KarateFeature(String content, String featureName, String cleanFileName) {
            this(content, featureName, cleanFileName, false);
        }

        public KarateFeature(String content, String featureName, String cleanFileName, boolean wasContentCleaned) {
            this.content = content;
            this.featureName = featureName;
            this.cleanFileName = cleanFileName;
            this.wasContentCleaned = wasContentCleaned;
        }

        public String getContent() { return content; }
        public String getFeatureName() { return featureName; }
        public String getCleanFileName() { return cleanFileName; }
        public boolean wasContentCleaned() { return wasContentCleaned; } // 

        public int getScenarioCount() {
            return countScenarios(content);
        }

        private int countScenarios(String content) {
            Pattern scenarioPattern = Pattern.compile("Scenario(?:\\s+Outline)?:", Pattern.CASE_INSENSITIVE);
            Matcher matcher = scenarioPattern.matcher(content);
            int count = 0;
            while (matcher.find()) {
                count++;
            }
            return count;
        }
    }

    /**
     *  內容清理結果類
     */
    public static class ContentCleaningResult {
        private final String originalContent;
        private final String cleanedContent;
        private final boolean wasModified;
        private final List<String> warnings;

        public ContentCleaningResult(String originalContent, String cleanedContent, boolean wasModified, List<String> warnings) {
            this.originalContent = originalContent;
            this.cleanedContent = cleanedContent;
            this.wasModified = wasModified;
            this.warnings = warnings != null ? warnings : new ArrayList<>();
        }

        public String getOriginalContent() { return originalContent; }
        public String getCleanedContent() { return cleanedContent; }
        public boolean wasModified() { return wasModified; }
        public List<String> getWarnings() { return warnings; }
        public boolean hasWarnings() { return !warnings.isEmpty(); }
    }

    //  配置選項
    private boolean enableAdvancedCleaning = true;
    private boolean strictValidation = true;

    /**
     * 從 AI 回應中提取 Karate Feature 內容（增強版）
     *
     * @param aiResponse AI 的回應文本
     * @return 提取結果
     */
    public ExtractionResult extractKarateFeatures(String aiResponse) {
        return extractKarateFeatures(aiResponse, enableAdvancedCleaning);
    }

    /**
     *  從 AI 回應中提取 Karate Feature 內容（支援進階清理）
     *
     * @param aiResponse AI 的回應文本
     * @param enableAdvancedCleaning 是否啟用進階內容清理
     * @return 提取結果
     */
    public ExtractionResult extractKarateFeatures(String aiResponse, boolean enableAdvancedCleaning) {
        if (aiResponse == null || aiResponse.trim().isEmpty()) {
            return new ExtractionResult(null, false, "AI 回應內容為空");
        }

        List<String> warnings = new ArrayList<>();
        List<KarateFeature> features = new ArrayList<>();
        String processedContent = aiResponse;

        //  Step 1: 進階內容清理（如果啟用）
        if (enableAdvancedCleaning) {
            ContentCleaningResult cleaningResult = performAdvancedCleaning(aiResponse);
            processedContent = cleaningResult.getCleanedContent();

            if (cleaningResult.wasModified()) {
                warnings.add("內容已進行進階清理處理");
            }
            warnings.addAll(cleaningResult.getWarnings());
        }

        // Step 2: 標準提取流程
        features.addAll(performStandardExtraction(processedContent, warnings));

        // Step 3: 如果標準提取失敗，嘗試更寬鬆的提取
        if (features.isEmpty()) {
            features.addAll(performLenientExtraction(processedContent, warnings));
        }

        if (features.isEmpty()) {
            return new ExtractionResult(null, false,
                    "無法在 AI 回應中找到有效的 Karate Feature 內容。請確認回應包含 Feature、Scenario 等 Karate 語法。",
                    warnings);
        }

        // 對每個 Feature 做檢查
        // 新增
        for (KarateFeature feature : features) {
            List<String> validationErrors = validateKarateScript(feature.getContent());
            if (!validationErrors.isEmpty()) {
                warnings.addAll(validationErrors);
            }
        }


        return new ExtractionResult(features, true,
                String.format("成功提取 %d 個 Karate Feature，共包含 %d 個 Scenario",
                        features.size(), features.stream().mapToInt(KarateFeature::getScenarioCount).sum()),
                warnings);
    }

    /**
     *  執行進階內容清理
     */
    public ContentCleaningResult performAdvancedCleaning(String rawContent) {
        List<String> warnings = new ArrayList<>();
        String originalContent = rawContent;
        String processedContent = rawContent;

        // 1. 移除常見的AI回應前綴
        String[] commonPrefixes = {
                "以下是生成的Karate測試案例：",
                "生成的Karate測試內容：",
                "補充後的Karate內容：",
                "完整的Karate feature文件內容：",
                "根據以下分析結果，請補充和完善Karate測試內容：",
                "```karate",
                "```gherkin",
                "```"
        };

        for (String prefix : commonPrefixes) {
            if (processedContent.contains(prefix)) {
                int startIndex = processedContent.indexOf(prefix) + prefix.length();
                processedContent = processedContent.substring(startIndex);
                warnings.add("移除了內容前綴: " + prefix);
                break;
            }
        }

        // 2. 移除常見的AI回應後綴
        String[] commonSuffixes = {
                "```",
                "以上是完整的測試案例",
                "希望這些測試案例符合您的要求",
                "請確認以上內容是否符合需求"
        };

        for (String suffix : commonSuffixes) {
            if (processedContent.contains(suffix)) {
                int endIndex = processedContent.lastIndexOf(suffix);
                processedContent = processedContent.substring(0, endIndex);
                warnings.add("移除了內容後綴: " + suffix);
                break;
            }
        }

        // 3. 移除分析報告區塊
        processedContent = removeAnalysisBlocks(processedContent, warnings);

        // 4. 標準清理
        processedContent = cleanKarateContent(processedContent);

        // 新增第5步：自動修正 def 與 Examples
        processedContent = fixKarateScript(processedContent);

        boolean wasModified = !processedContent.trim().equals(originalContent.trim());

        return new ContentCleaningResult(originalContent, processedContent, wasModified, warnings);
    }

    /**
     *  移除分析報告區塊
     */
    private String removeAnalysisBlocks(String content, List<String> warnings) {
        // 移除檢查結果區塊
        Pattern analysisPattern = Pattern.compile(
                "檢查結果：.*?(?=Feature:|$)",
                Pattern.DOTALL | Pattern.CASE_INSENSITIVE
        );

        Matcher matcher = analysisPattern.matcher(content);
        if (matcher.find()) {
            content = matcher.replaceAll("");
            warnings.add("移除了分析報告區塊");
        }

        // 移除建議改進區塊
        Pattern suggestionPattern = Pattern.compile(
                "建議改進：.*?(?=Feature:|$)",
                Pattern.DOTALL | Pattern.CASE_INSENSITIVE
        );

        matcher = suggestionPattern.matcher(content);
        if (matcher.find()) {
            content = matcher.replaceAll("");
            warnings.add("移除了建議改進區塊");
        }

        return content;
    }

    /**
     *  執行標準提取流程
     */
    private List<KarateFeature> performStandardExtraction(String content, List<String> warnings) {
        List<KarateFeature> features = new ArrayList<>();

        // 方法1：尋找 ```karate...``` 或 ```gherkin...``` 代碼區塊
        extractFromCodeBlocks(content, features, "(?:karate|gherkin)");

        // 方法2：如果沒找到，尋找一般的 ``` 代碼區塊
        if (features.isEmpty()) {
            extractFromCodeBlocks(content, features, "");
        }

        // 方法3：如果還是沒找到，尋找 Feature: 開頭的內容區塊
        if (features.isEmpty()) {
            extractFromFeatureBlocks(content, features);
        }

        return features;
    }

    /**
     *  執行寬鬆提取（容錯模式）
     */
    private List<KarateFeature> performLenientExtraction(String content, List<String> warnings) {
        List<KarateFeature> features = new ArrayList<>();

        // 嘗試將整個內容作為單一Feature
        String cleanedContent = cleanKarateContent(content);
        if (isValidKarateContent(cleanedContent, false)) { // 使用寬鬆驗證
            String featureName = extractFeatureName(cleanedContent);
            if (featureName == null) {
                featureName = "GeneratedTest";
            }
            features.add(new KarateFeature(cleanedContent, featureName, cleanFileName(featureName), true));
            warnings.add("使用寬鬆模式提取整個內容作為單一Feature");
        }

        return features;
    }

    /**
     * 從對話歷史中取得最新的 AI 回應
     */
    public String getLatestAiResponse(String conversationHistory) {
        if (conversationHistory == null || conversationHistory.trim().isEmpty()) {
            return null;
        }

        String[] parts = conversationHistory.split("AI：");
        if (parts.length > 1) {
            // 取得最後一個 AI 回應
            String lastAiResponse = parts[parts.length - 1];
            // 移除後續的使用者輸入（如果有的話）
            int nextUserInput = lastAiResponse.indexOf("你：");
            if (nextUserInput != -1) {
                lastAiResponse = lastAiResponse.substring(0, nextUserInput);
            }
            return lastAiResponse.trim();
        }
        return null;
    }

    /**
     * 從代碼區塊中提取 Karate 內容
     */
    private void extractFromCodeBlocks(String response, List<KarateFeature> features, String language) {
        String patternStr = language.isEmpty() ?
                "```\\s*\\n(.*?)```" :
                "```" + language + "\\s*\\n(.*?)```";

        Pattern pattern = Pattern.compile(patternStr, Pattern.DOTALL);
        Matcher matcher = pattern.matcher(response);

        while (matcher.find()) {
            String content = matcher.group(1).trim();
            if (isValidKarateContent(content)) {
                String featureName = extractFeatureName(content);
                if (featureName == null) {
                    featureName = "GeneratedTest_" + (features.size() + 1);
                }
                features.add(new KarateFeature(content, featureName, cleanFileName(featureName)));
            }
        }
    }

    /**
     * 從 Feature 區塊中提取內容
     */
    private void extractFromFeatureBlocks(String response, List<KarateFeature> features) {
        Pattern featurePattern = Pattern.compile("(Feature:.*?)(?=Feature:|$)", Pattern.DOTALL);
        Matcher featureMatcher = featurePattern.matcher(response);

        while (featureMatcher.find()) {
            String content = featureMatcher.group(1).trim();
            if (isValidKarateContent(content)) {
                String featureName = extractFeatureName(content);
                if (featureName == null) {
                    featureName = "GeneratedTest_" + (features.size() + 1);
                }
                features.add(new KarateFeature(content, featureName, cleanFileName(featureName)));
            }
        }
    }

    /**
     * 檢查內容是否為有效的 Karate Feature
     */
    public boolean isValidKarateContent(String content) {
        return isValidKarateContent(content, strictValidation);
    }

    /**
     *  檢查內容是否為有效的 Karate Feature（支援嚴格/寬鬆模式）
     */
    public boolean isValidKarateContent(String content, boolean strict) {
        if (content == null || content.trim().isEmpty()) {
            return false;
        }

        String lowerContent = content.toLowerCase();

        // 必須包含 Feature 聲明
        boolean hasFeature = lowerContent.contains("feature:");

        if (strict) {
            // 嚴格模式：必須包含 Scenario 和 Gherkin 關鍵字
            boolean hasScenario = lowerContent.contains("scenario:") || lowerContent.contains("scenario outline:");
            boolean hasGherkinKeywords = lowerContent.contains("given") ||
                    lowerContent.contains("when") ||
                    lowerContent.contains("then") ||
                    lowerContent.contains("and") ||
                    lowerContent.contains("but");
            return hasFeature && hasScenario && hasGherkinKeywords;
        } else {
            // 寬鬆模式：只要有 Feature 即可
            return hasFeature;
        }
    }

    /**
     * 清理 Karate 內容，移除不必要的格式（增強版）
     * 移除 (修改html標記避免karate中的參數<>被刪除)
     */
    public String cleanKarateContent(String content) {
        if (content == null) {
            return "";
        }

        // 移除 markdown 格式標記
        content = content.replaceAll("```[a-zA-Z]*\\s*\\n", "");
        content = content.replaceAll("```\\s*$", "");

        //  移除HTML標記（如果有）
        //content = content.replaceAll("<[^>]+>", "");

        //  移除行號（如果有）
        content = content.replaceAll("^\\d+\\s*[:|.]\\s*", "");

        // 移除過多的空行
        content = content.replaceAll("\\n{3,}", "\n\n");

        //  移除行首尾多餘的空白字符
        String[] lines = content.split("\n");
        StringBuilder cleanedContent = new StringBuilder();
        for (String line : lines) {
            cleanedContent.append(line.trim()).append("\n");
        }

        return cleanedContent.toString().trim();
    }

    /**
     * 從 Karate Feature 中提取 Feature 名稱
     */
    public String extractFeatureName(String karateContent) {
        if (karateContent == null) {
            return null;
        }

        Pattern featurePattern = Pattern.compile("Feature:\\s*(.+)", Pattern.CASE_INSENSITIVE);
        Matcher matcher = featurePattern.matcher(karateContent);

        if (matcher.find()) {
            return matcher.group(1).trim();
        }

        return null;
    }

    /**
     * 清理檔名，移除不合法字符
     */
    public String cleanFileName(String fileName) {
        if (fileName == null || fileName.trim().isEmpty()) {
            return "UnknownFeature";
        }

        // 移除或替換不合法的檔名字符
        return fileName.replaceAll("[<>:\"/\\\\|?*]", "_")
                .replaceAll("\\s+", "_")
                .replaceAll("_{2,}", "_")
                .replaceAll("^_|_$", "")
                .trim();
    }

    /**
     * 驗證並統計 Karate 內容的詳細信息
     */
    public String analyzeKarateContent(String content) {
        if (!isValidKarateContent(content)) {
            return "無效的 Karate Feature 內容";
        }

        StringBuilder analysis = new StringBuilder();

        // 統計 Feature 數量
        Pattern featurePattern = Pattern.compile("Feature:", Pattern.CASE_INSENSITIVE);
        Matcher featureMatcher = featurePattern.matcher(content);
        int featureCount = 0;
        while (featureMatcher.find()) featureCount++;

        // 統計 Scenario 數量
        Pattern scenarioPattern = Pattern.compile("Scenario(?:\\s+Outline)?:", Pattern.CASE_INSENSITIVE);
        Matcher scenarioMatcher = scenarioPattern.matcher(content);
        int scenarioCount = 0;
        while (scenarioMatcher.find()) scenarioCount++;

        // 統計步驟數量
        Pattern stepPattern = Pattern.compile("^\\s*(?:Given|When|Then|And|But)\\s+", Pattern.MULTILINE | Pattern.CASE_INSENSITIVE);
        Matcher stepMatcher = stepPattern.matcher(content);
        int stepCount = 0;
        while (stepMatcher.find()) stepCount++;

        analysis.append(String.format("Features: %d, Scenarios: %d, Steps: %d",
                featureCount, scenarioCount, stepCount));

        return analysis.toString();
    }

    // 新增函式，放在 class 內
    // yogurt
    public static List<String> validateKarateScript(String content) {
        List<String> warnings = new ArrayList<>();

        if (content == null || content.trim().isEmpty()) {
            warnings.add("Karate 內容為空");
            return warnings;
        }

        // 1. 檢查所有 <參數> 是否正確
        Pattern paramPattern = Pattern.compile("<([^>]+)>");
        Matcher paramMatcher = paramPattern.matcher(content);
        while (paramMatcher.find()) {
            String param = paramMatcher.group(1).trim();
            if (param.isEmpty()) {
                warnings.add("發現空的 <> 參數");
            }
        }

        // 2. 檢查等號後是否有值
        Pattern equalsPattern = Pattern.compile("=\\s*$", Pattern.MULTILINE);
        Matcher equalsMatcher = equalsPattern.matcher(content);
        if (equalsMatcher.find()) {
            warnings.add("發現 '=' 後沒有值（需補預設值或 <參數>）");
        }

        // 3. 檢查 Scenario Outline 是否有 Examples
        Pattern scenarioOutlinePattern =
                Pattern.compile("Scenario\\s+Outline:", Pattern.CASE_INSENSITIVE);
        Matcher outlineMatcher = scenarioOutlinePattern.matcher(content);

        while (outlineMatcher.find()) {
            int start = outlineMatcher.end();
            int nextScenario = content.indexOf("Scenario", start);
            String block = nextScenario == -1
                    ? content.substring(start)
                    : content.substring(start, nextScenario);

            if (!block.toLowerCase().contains("examples:")) {
                warnings.add("Scenario Outline 缺少 Examples 欄位，Karate 將無法執行");
            }
        }

        return warnings;
    }

    /**
     * 修正 Karate 腳本格式
     * - 移除 Examples 表格內的註解
     * - 自動為變數加上 <> 符號
     * - 支援多個 Scenario Outline
     */
    public static String fixKarateScript(String content) {
        if (content == null || content.trim().isEmpty()) {
            return content;
        }

        // ===== 第一階段：清理 Examples 表格內的註解 =====

        // 建立旗標，追蹤目前是否在 Examples 表格區域內
        boolean inExamples = false;
        // 建立 List 來存放清理後的每一行
        List<String> cleaned = new ArrayList<>();

        // 將整個內容按換行符號分割，逐行處理
        for (String line : content.split("\\R")) {
            // 去除該行前後的空白，方便判斷
            String trimmed = line.trim();

            // 如果這行是 "Examples:" 開頭
            if (trimmed.startsWith("Examples:")) {
                // 設定旗標：進入 Examples 區域
                inExamples = true;
                // 把這行原封不動加入結果
                cleaned.add(line);
                // 跳過後面的處理，繼續下一行
                continue;
            }

            // 如果目前在 Examples 區域內，且這行是以 | 開頭（表格的一行）
            if (inExamples && trimmed.startsWith("|")) {
                // 只移除「表格結尾的最後一個 | 之後」才出現的註解，
                // 避免誤刪儲存格內容本身含有的 # 字元（例如測試特殊字元 !@#$%）
                String tableLine = trimmed;
                int lastPipe = tableLine.lastIndexOf('|');
                if (lastPipe != -1 && lastPipe < tableLine.length() - 1) {
                    String afterLastPipe = tableLine.substring(lastPipe + 1);
                    int hashIndex = afterLastPipe.indexOf('#');
                    if (hashIndex != -1) {
                        tableLine = tableLine.substring(0, lastPipe + 1 + hashIndex);
                    }
                }
                cleaned.add(tableLine.trim());
                // 跳過後面的處理，繼續下一行
                continue;
            }

            // 如果目前在 Examples 區域內，但這行不是空的也不是 | 開頭
            if (inExamples && !trimmed.isEmpty() && !trimmed.startsWith("|")) {
                // 表示已經離開 Examples 表格區域了
                inExamples = false;
            }

            // 其他行（不在 Examples 表格內的行）都原封不動保留
            cleaned.add(line);
        }

        // 將清理後的所有行用換行符號接回成一個完整字串
        content = String.join("\n", cleaned);

        // ===== 第二階段：將內容分割成多個獨立的 Scenario，分別處理 =====

        // 將整個腳本切割成多個 Scenario
        List<String> scenarios = splitScenarios(content);
        // 建立 List 來存放處理後的每個 Scenario
        List<String> processedScenarios = new ArrayList<>();

        // 對每個 Scenario 分別處理
        for (String scenario : scenarios) {
            // 處理單個 Scenario，並將結果加入 List
            processedScenarios.add(processScenario(scenario));
        }

        // 用兩個換行符號（一個空行）連接所有處理後的 Scenario，並回傳
        return String.join("\n\n", processedScenarios);
    }

    /**
     * 將整個腳本內容分割成多個獨立的 Scenario Outline
     */
    private static List<String> splitScenarios(String content) {
        // 建立 List 來存放所有切割出來的 Scenario
        List<String> scenarios = new ArrayList<>();
        // 建立 List 來暫存目前正在收集的 Scenario 的所有行
        List<String> currentScenario = new ArrayList<>();
        // 建立旗標，追蹤目前是否在 Examples 表格內
        boolean inExamplesTable = false;

        // 將內容按換行符號分割，-1 表示保留所有空行
        for (String line : content.split("\\R", -1)) {
            // 去除該行前後的空白，方便判斷
            String trimmed = line.trim();

            // 如果這行是 "Examples:" 開頭
            if (trimmed.startsWith("Examples:")) {
                // 設定旗標：進入 Examples 表格
                inExamplesTable = true;
                // 如果目前在表格內，但這行不是空的也不是 | 開頭
            } else if (inExamplesTable && !trimmed.isEmpty() && !trimmed.startsWith("|")) {
                // 表示已經離開 Examples 表格
                inExamplesTable = false;
            }

            // 如果不在 Examples 表格內，且這行是新的 Scenario 或註解開頭
            // 且目前已經收集了一些行（表示已有一個 Scenario 在處理中）
            if (!inExamplesTable && (trimmed.startsWith("Scenario") || trimmed.startsWith("#"))
                    && !currentScenario.isEmpty()) {

                // 檢查目前收集的 Scenario 是否已經有 Examples 區域（表示完整）
                boolean hasExamples = false;
                // 遍歷目前收集的所有行
                for (String l : currentScenario) {
                    // 如果有找到 "Examples:" 開頭的行
                    if (l.trim().startsWith("Examples:")) {
                        // 設定旗標：這個 Scenario 是完整的
                        hasExamples = true;
                        // 找到了就可以跳出迴圈
                        break;
                    }
                }

                // 如果上一個 Scenario 已經完整（有 Examples）
                if (hasExamples) {
                    // 移除目前收集的 Scenario 尾部的空行（避免重複空行）
                    while (!currentScenario.isEmpty() && currentScenario.get(currentScenario.size() - 1).trim().isEmpty()) {
                        currentScenario.remove(currentScenario.size() - 1);
                    }
                    // 將這個完整的 Scenario 加入結果 List（用換行符號接成字串）
                    scenarios.add(String.join("\n", currentScenario));
                    // 清空暫存 List，準備收集下一個 Scenario
                    currentScenario = new ArrayList<>();
                }
            }

            // 將目前這行加入暫存的 Scenario 中
            currentScenario.add(line);
        }

        // 迴圈結束後，如果還有未處理的 Scenario（最後一個）
        if (!currentScenario.isEmpty()) {
            // 將最後一個 Scenario 也加入結果 List
            scenarios.add(String.join("\n", currentScenario));
        }

        // 回傳所有切割好的 Scenario
        return scenarios;
    }

    /**
     * 處理單一個 Scenario Outline，為變數加上 <> 符號
     */
    private static String processScenario(String scenarioContent) {
        // 將這個 Scenario 的內容按換行符號分割成每一行
        List<String> lines = Arrays.asList(scenarioContent.split("\\R"));
        // 建立 List 來存放處理後的每一行
        List<String> result = new ArrayList<>();

        // 從這個 Scenario 的 Examples 表格中提取所有欄位名稱（headers）
        Set<String> headers = extractHeaders(lines);

        // 建立旗標，追蹤目前是否在 Examples 區域內
        boolean inExamples = false;

        // 逐行處理這個 Scenario 的每一行
        for (String line : lines) {
            // 去除該行前後的空白，方便判斷
            String trimmed = line.trim();

            // 如果這行是空行，原封不動保留
            if (trimmed.isEmpty()) {
                result.add(line);
                continue;
            }

            // 如果這行是 "Examples:" 開頭
            if (trimmed.startsWith("Examples:")) {
                // 設定旗標：進入 Examples 區域
                inExamples = true;
                // 加入 "Examples:" 這行
                result.add("Examples:");
                continue;
            }

            // 如果目前在 Examples 區域內
            if (inExamples) {
                // 且這行是以 | 開頭（表格的一行）
                if (trimmed.startsWith("|")) {
                    // 移除這行中所有的 < 和 > 符號
                    result.add(trimmed.replaceAll("<|>", ""));
                }
                continue;
            }

            // 如果這行是註解（# 開頭），原封不動保留
            if (trimmed.startsWith("#")) {
                result.add(line);
                continue;
            }

            // 如果這行是 Scenario 標題，原封不動保留
            if (trimmed.startsWith("Scenario")) {
                result.add(line);
                continue;
            }

            // ===== 處理 def 變數宣告的行 =====
            // 檢查這行是否符合 "Given def xxx =" 或 "def xxx =" 的格式
            if (trimmed.matches("^(Given\\s+)?def\\s+\\w+\\s*=.*")) {
                // 建立正規表達式，用來擷取變數名稱和等號右邊的內容
                Matcher m = Pattern
                        .compile("^(Given\\s+)?def\\s+(\\w+)\\s*=\\s*(.*)$")
                        .matcher(trimmed);

                // 如果正規表達式有匹配成功
                if (m.find()) {
                    // 取得 "Given " 前綴（如果有的話）
                    String prefix = m.group(1) == null ? "" : m.group(1);
                    // 取得變數名稱（等號左邊）
                    String var = m.group(2);
                    // 取得等號右邊的內容
                    String rhs = m.group(3);

                    // 檢查：如果這個變數名稱在 Examples 表格的欄位中
                    if (headers.contains(var)) {
                        // 強制將整行改為 "def 變數名 = <變數名>"
                        result.add(prefix + "def " + var + " = <" + var + ">");
                        continue;
                    }

                    // 如果變數名稱不在 Examples 中，處理等號右邊的內容
                    // 將右邊出現的任何 header 變數都加上 <> 符號
                    rhs = replaceHeaders(rhs, headers);
                    // 組合回完整的 def 宣告並加入結果
                    result.add(prefix + "def " + var + " = " + rhs);
                    continue;
                }
            }

            // ===== 處理非 def 的 Given / When / Then / And 行 =====
            // 檢查這行是否以這些關鍵字開頭
            if (trimmed.matches("^(Given|When|Then|And)\\s+.*")) {
                // 將這行中出現的任何 header 變數都加上 <> 符號
                String fixed = replaceHeaders(trimmed, headers);
                result.add(fixed);
                continue;
            }

            // 其他不符合上述規則的行，原封不動保留
            result.add(line);
        }

        // 將處理後的所有行用換行符號接回成字串並回傳
        return String.join("\n", result);
    }

    /**
     * 從 Scenario 的 Examples 表格中提取所有欄位名稱
     */
    private static Set<String> extractHeaders(List<String> lines) {
        // 建立 LinkedHashSet 來存放欄位名稱（保持順序且不重複）
        Set<String> headers = new LinkedHashSet<>();
        // 建立旗標，追蹤是否進入 Examples 區域
        boolean inExamples = false;

        // 逐行檢查
        for (String line : lines) {
            // 如果這行是 "Examples:" 開頭
            if (line.trim().startsWith("Examples:")) {
                // 設定旗標：進入 Examples 區域
                inExamples = true;
                continue;
            }
            // 如果已經在 Examples 區域內，且這行是以 | 開頭（表格的一行）
            if (inExamples && line.trim().startsWith("|")) {
                // 將這行用 | 分割成多個部分
                for (String c : line.split("\\|")) {
                    // 去除每個部分前後的空白，得到欄位名稱
                    String h = c.trim();
                    // 如果欄位名稱不是空的，加入 Set
                    if (!h.isEmpty()) {
                        headers.add(h);
                    }
                }
                // 只處理第一行表格（欄位名稱那行），處理完就跳出
                break;
            }
        }

        // 回傳所有提取到的欄位名稱
        return headers;
    }

    /**
     * 將一行文字中出現的所有 header 變數名稱加上 <> 符號
     */
    private static String replaceHeaders(String line, Set<String> headers) {
        // 遍歷所有的 header 欄位名稱
        for (String h : headers) {
            // ✅ 修正：如果這一行已經出現過 <header> 這個佔位符，代表這個變數
            //    已經被正確標記過了，不要再用裸字比對去找「長得一樣的字」，
            //    否則會把本來就是固定路徑片段、剛好跟欄位名同名的字也包進去。
            //    例如 Given path '/breed/<breed>/images' 裡，前面的 "breed" 是
            //    URL 固定片段、後面的 "<breed>" 才是變數，沒有這個檢查的話
            //    "breed" 會被誤判成還沒加 <> 的變數，二次包裝成
            //    '/<breed>/<breed>/images'，導致實際送出的 URL 是錯的。
            if (line.contains("<" + h + ">")) {
                continue;
            }
            // 使用正規表達式替換：
            // (?<!<) = 前面不是 < （避免重複加）
            // \b = 單字邊界（確保完整單字）
            // Pattern.quote(h) = 欄位名稱（處理特殊字元）
            // \b = 單字邊界
            // (?!>) = 後面不是 > （避免重複加）
            // 替換成 <欄位名稱>
            line = line.replaceAll(
                    "(?<!<)\\b" + Pattern.quote(h) + "\\b(?!>)",
                    "<" + h + ">"
            );
        }
        // 回傳處理後的行
        return line;
    }

    //  配置方法
    public void setEnableAdvancedCleaning(boolean enableAdvancedCleaning) {
        this.enableAdvancedCleaning = enableAdvancedCleaning;
    }

    public void setStrictValidation(boolean strictValidation) {
        this.strictValidation = strictValidation;
    }

    public boolean isAdvancedCleaningEnabled() {
        return enableAdvancedCleaning;
    }

    public boolean isStrictValidationEnabled() {
        return strictValidation;
    }
}