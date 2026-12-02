package Fewshot;

import Prompts.PromptLibrary;
import FileChooser.MultiFileChooser.FileData;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * Few-shot 範例管理器 (簡化版) -  支援自定義 Prompt 整合
 * 負責載入固定路徑的 few-shot 範例檔案，並組合 few-shot prompt
 */
public class FewShotManager {

    /**
     * Few-shot 範例類型列舉
     */
    public enum ExampleType {
        SWAGGER("Swagger範例", "example_swagger.json"),
        DEPENDENCY("相依圖範例", "example_odg.dot"),
        KARATE("Karate範例", "example.feature");

        private final String description;
        private final String defaultFileName;

        ExampleType(String description, String defaultFileName) {
            this.description = description;
            this.defaultFileName = defaultFileName;
        }

        public String getDescription() { return description; }
        public String getDefaultFileName() { return defaultFileName; }
    }

    /**
     * Few-shot 載入結果
     */
    public static class LoadResult {
        private final boolean success;
        private final List<FileData> fewShotFiles;
        private final List<String> messages;

        public LoadResult(boolean success, List<FileData> fewShotFiles, List<String> messages) {
            this.success = success;
            this.fewShotFiles = fewShotFiles != null ? fewShotFiles : new ArrayList<>();
            this.messages = messages != null ? messages : new ArrayList<>();
        }

        public boolean isSuccess() { return success; }
        public List<FileData> getFewShotFiles() { return fewShotFiles; }
        public List<String> getMessages() { return messages; }
    }

    // 固定的 Few-shot 提示模板
    //  自定義 Prompt 分隔符
    private static final String CUSTOM_PROMPT_SEPARATOR = "=".repeat(80);

    /** 範例放在別的位置時，用 -Dlatga.fewshot.dir 指定 */
    private static final String DEFAULT_BASE_PATH = "fewshot";

    private final String basePath;

    /**
     * 建構子 - 使用預設路徑
     */
    public FewShotManager() {
        this.basePath = System.getProperty("latga.fewshot.dir", DEFAULT_BASE_PATH);
    }

    /**
     * 建構子 - 使用指定的基礎路徑
     * @param basePath few-shot 範例檔案的基礎路徑
     */
    public FewShotManager(String basePath) {
        this.basePath = basePath != null ? basePath : DEFAULT_BASE_PATH;
    }

    /**
     * 載入所有 Few-shot 範例檔案
     * @return 載入結果
     */
    public LoadResult loadFewShotExamples() {
        List<FileData> fewShotFiles = new ArrayList<>();
        List<String> messages = new ArrayList<>();

        for (ExampleType type : ExampleType.values()) {
            String filePath = buildFilePath(type);

            try {
                Path path = Paths.get(filePath);
                if (Files.exists(path)) {
                    String content = Files.readString(path);
                    fewShotFiles.add(new FileData(filePath, content));
                    String message = " 載入 " + type.getDescription() + ": " + path.getFileName();
                    messages.add(message);
                } else {
                    String message = " " + type.getDescription() + " 檔案不存在: " + filePath;
                    messages.add(message);
                }
            } catch (IOException e) {
                String message = " 讀取 " + type.getDescription() + " 時發生錯誤: " + e.getMessage();
                messages.add(message);
            }
        }

        boolean success = !fewShotFiles.isEmpty();
        return new LoadResult(success, fewShotFiles, messages);
    }

    /**
     *  組合完整的 Few-shot Prompt（支援自定義 Prompt）
     * @param loadResult Few-shot 載入結果
     * @param mainPrompt 主要的 prompt 內容
     * @param userFiles 用戶選擇的檔案
     * @param customPrompt 用戶自定義的 prompt（可選）
     * @return 組合後的完整 prompt
     */
    public String buildCompletePrompt(LoadResult loadResult, String mainPrompt, List<FileData> userFiles, String customPrompt) {
        StringBuilder combinedPrompt = new StringBuilder();

        // 1. 加入主要提示
        combinedPrompt.append(mainPrompt);

        //  2. 如果有自定義 prompt，優先加入並給予高權重
        if (customPrompt != null && !customPrompt.trim().isEmpty()) {
            combinedPrompt.append(PromptLibrary.render("fewshot/assembly", "part01", "CUSTOM_PROMPT_SEPARATOR", CUSTOM_PROMPT_SEPARATOR, "value2", customPrompt.trim()));
        }

        // 3. 加入用戶檔案
        if (userFiles != null && !userFiles.isEmpty()) {
            combinedPrompt.append(PromptLibrary.render("fewshot/assembly", "part02", "CUSTOM_PROMPT_SEPARATOR", CUSTOM_PROMPT_SEPARATOR));

            for (int i = 0; i < userFiles.size(); i++) {
                FileData fileData = userFiles.get(i);
                combinedPrompt.append(PromptLibrary.render("fewshot/assembly", "part03", "value1", i + 1, "value2", fileData.getFileName(), "value3", fileData.getContent()));
            }
        }

        // 4. 加入 Few-shot 範例（保持原邏輯但加入自定義 prompt 提醒）
        if (loadResult.isSuccess() && !loadResult.getFewShotFiles().isEmpty()) {
            combinedPrompt.append(PromptLibrary.render("fewshot/assembly", "part04", "CUSTOM_PROMPT_SEPARATOR", CUSTOM_PROMPT_SEPARATOR, "DEFAULT_FEWSHOT_PROMPT_TEMPLATE", PromptLibrary.get("fewshot/example_intro")));

            // 加入 Few-shot 範例檔案
            for (int i = 0; i < loadResult.getFewShotFiles().size(); i++) {
                FileData fileData = loadResult.getFewShotFiles().get(i);
                combinedPrompt.append(PromptLibrary.render("fewshot/assembly", "part05", "value1", i + 1, "value2", fileData.getFileName(), "value3", fileData.getContent()));
            }

            combinedPrompt.append(PromptLibrary.render("fewshot/assembly", "part06", "CUSTOM_PROMPT_SEPARATOR", CUSTOM_PROMPT_SEPARATOR));

            //  根據是否有自定義 prompt 給出不同的最終指導
            if (customPrompt != null && !customPrompt.trim().isEmpty()) {
                combinedPrompt.append(PromptLibrary.get("fewshot/assembly", "part07"));
            } else {
                combinedPrompt.append(PromptLibrary.get("fewshot/assembly", "part08"));
            }

            combinedPrompt.append(PromptLibrary.render("fewshot/assembly", "part09", "CUSTOM_PROMPT_SEPARATOR", CUSTOM_PROMPT_SEPARATOR));
        } else {
            // 沒有 Few-shot 範例時的處理
            if (customPrompt != null && !customPrompt.trim().isEmpty()) {
                combinedPrompt.append(PromptLibrary.render("fewshot/assembly", "part10", "CUSTOM_PROMPT_SEPARATOR", CUSTOM_PROMPT_SEPARATOR));
            }
        }

        return combinedPrompt.toString();
    }

    /**
     *  快速建立完整的 Prompt（支援自定義 Prompt）
     * @param mainPrompt 主要的 prompt 內容
     * @param userFiles 用戶選擇的檔案
     * @param customPrompt 用戶自定義的 prompt（可選）
     * @return 組合後的完整 prompt
     */
    public String buildCompletePrompt(String mainPrompt, List<FileData> userFiles, String customPrompt) {
        LoadResult loadResult = loadFewShotExamples();
        return buildCompletePrompt(loadResult, mainPrompt, userFiles, customPrompt);
    }

    /**
     *  保持向後兼容的方法（無自定義 prompt）
     * @param mainPrompt 主要的 prompt 內容
     * @param userFiles 用戶選擇的檔案
     * @return 組合後的完整 prompt
     */
    public String buildCompletePrompt(String mainPrompt, List<FileData> userFiles) {
        return buildCompletePrompt(mainPrompt, userFiles, null);
    }

    /**
     *  僅使用自定義 Prompt 構建（適用於某些特殊場景）
     * @param customPrompt 用戶自定義的 prompt
     * @param userFiles 用戶選擇的檔案
     * @return 組合後的 prompt
     */
    public String buildCustomPromptOnly(String customPrompt, List<FileData> userFiles) {
        if (customPrompt == null || customPrompt.trim().isEmpty()) {
            throw new IllegalArgumentException("自定義 Prompt 不能為空");
        }

        StringBuilder prompt = new StringBuilder();

        // 加入自定義指令
        prompt.append(PromptLibrary.render("fewshot/assembly", "part11", "CUSTOM_PROMPT_SEPARATOR", CUSTOM_PROMPT_SEPARATOR, "value2", customPrompt.trim()));

        // 加入用戶檔案
        if (userFiles != null && !userFiles.isEmpty()) {
            prompt.append(PromptLibrary.render("fewshot/assembly", "part12", "CUSTOM_PROMPT_SEPARATOR", CUSTOM_PROMPT_SEPARATOR));

            for (int i = 0; i < userFiles.size(); i++) {
                FileData fileData = userFiles.get(i);
                prompt.append(PromptLibrary.render("fewshot/assembly", "part13", "value1", i + 1, "value2", fileData.getFileName(), "value3", fileData.getContent()));
            }

            prompt.append(PromptLibrary.render("fewshot/assembly", "part14", "CUSTOM_PROMPT_SEPARATOR", CUSTOM_PROMPT_SEPARATOR));
        }

        // 最終指導
        prompt.append(PromptLibrary.get("fewshot/assembly", "part15"));

        return prompt.toString();
    }

    /**
     *  驗證自定義 Prompt 的合法性
     * @param customPrompt 自定義 prompt
     * @return 驗證結果和建議
     */
    public PromptValidationResult validateCustomPrompt(String customPrompt) {
        List<String> warnings = new ArrayList<>();
        List<String> suggestions = new ArrayList<>();
        boolean isValid = true;

        if (customPrompt == null) {
            return new PromptValidationResult(true, "無自定義 Prompt", new ArrayList<>(), new ArrayList<>());
        }

        String trimmed = customPrompt.trim();

        // 空白檢查
        if (trimmed.isEmpty()) {
            return new PromptValidationResult(true, "無自定義 Prompt", new ArrayList<>(), new ArrayList<>());
        }

        // 長度檢查
        if (trimmed.length() > 5000) {
            warnings.add("自定義 Prompt 過長 (" + trimmed.length() + " 字元)，可能影響處理效能");
            suggestions.add("建議將 Prompt 精簡到 2000 字元以內");
        }

        if (trimmed.length() < 10) {
            warnings.add("自定義 Prompt 過短，可能無法提供足夠的指導");
            suggestions.add("建議提供更詳細的指令說明");
        }

        // 內容檢查
        if (trimmed.toLowerCase().contains("ignore") || trimmed.toLowerCase().contains("忽略")) {
            warnings.add("檢測到可能的忽略指令，請確認是否為預期行為");
        }

        // 格式建議
        if (!trimmed.contains("-") && !trimmed.contains("•") && !trimmed.contains("*")) {
            suggestions.add("建議使用條列式格式 (-, •, *) 來提高可讀性");
        }

        // 關鍵字檢查
        String[] recommendedKeywords = {"測試", "test", "karate", "scenario", "feature", "驗證", "檢查"};
        boolean hasRelevantKeyword = false;
        for (String keyword : recommendedKeywords) {
            if (trimmed.toLowerCase().contains(keyword.toLowerCase())) {
                hasRelevantKeyword = true;
                break;
            }
        }

        if (!hasRelevantKeyword) {
            suggestions.add("建議包含測試相關的關鍵字以提高指令的針對性");
        }

        return new PromptValidationResult(isValid, "自定義 Prompt 驗證完成", warnings, suggestions);
    }

    /**
     *  自定義 Prompt 驗證結果類別
     */
    public static class PromptValidationResult {
        private final boolean valid;
        private final String message;
        private final List<String> warnings;
        private final List<String> suggestions;

        public PromptValidationResult(boolean valid, String message, List<String> warnings, List<String> suggestions) {
            this.valid = valid;
            this.message = message;
            this.warnings = warnings != null ? warnings : new ArrayList<>();
            this.suggestions = suggestions != null ? suggestions : new ArrayList<>();
        }

        public boolean isValid() { return valid; }
        public String getMessage() { return message; }
        public List<String> getWarnings() { return warnings; }
        public List<String> getSuggestions() { return suggestions; }

        public boolean hasWarnings() { return !warnings.isEmpty(); }
        public boolean hasSuggestions() { return !suggestions.isEmpty(); }
    }

    /**
     * 檢查 Few-shot 範例檔案是否存在
     * @return 檢查結果列表
     */
    public List<String> checkExampleFiles() {
        List<String> results = new ArrayList<>();

        for (ExampleType type : ExampleType.values()) {
            String filePath = buildFilePath(type);
            boolean exists = Files.exists(Paths.get(filePath));
            String status = exists ? "" : "";
            results.add(String.format("%s %s: %s", status, type.getDescription(), filePath));
        }

        return results;
    }

    /**
     *  取得當前配置資訊（包含自定義 Prompt 支援資訊）
     * @return 配置資訊字串
     */
    public String getConfigInfo() {
        StringBuilder info = new StringBuilder();
        info.append(" Few-shot 管理器配置：\n");
        info.append("    基礎路徑: ").append(basePath).append("\n");
        info.append("    支援類型: ").append(ExampleType.values().length).append(" 種\n");
        info.append("    自定義 Prompt:  已支援\n"); //  添加自定義 prompt 支援資訊

        for (ExampleType type : ExampleType.values()) {
            info.append("      - ").append(type.getDescription()).append(" (").append(type.getDefaultFileName()).append(")\n");
        }

        //  添加自定義 Prompt 功能說明
        info.append("\n 自定義 Prompt 功能：\n");
        info.append("   - 支援用戶自定義指令\n");
        info.append("   - 優先級高於預設行為\n");
        info.append("   - 自動驗證和建議\n");
        info.append("   - 與 Few-shot 範例智能整合\n");

        return info.toString();
    }

    /**
     * 取得基礎路徑
     * @return 基礎路徑
     */
    public String getBasePath() {
        return basePath;
    }

    /**
     *  取得自定義 Prompt 使用統計
     * @param customPrompt 自定義 prompt
     * @return 統計資訊
     */
    public CustomPromptStats getCustomPromptStats(String customPrompt) {
        if (customPrompt == null || customPrompt.trim().isEmpty()) {
            return new CustomPromptStats(0, 0, 0, false);
        }

        String trimmed = customPrompt.trim();
        int charCount = trimmed.length();
        int lineCount = trimmed.split("\n").length;
        int wordCount = trimmed.split("\\s+").length;
        boolean hasStructure = trimmed.contains("-") || trimmed.contains("•") || trimmed.contains("*") || trimmed.contains("1.");

        return new CustomPromptStats(charCount, lineCount, wordCount, hasStructure);
    }

    /**
     *  自定義 Prompt 統計資訊類別
     */
    public static class CustomPromptStats {
        private final int charCount;
        private final int lineCount;
        private final int wordCount;
        private final boolean hasStructure;

        public CustomPromptStats(int charCount, int lineCount, int wordCount, boolean hasStructure) {
            this.charCount = charCount;
            this.lineCount = lineCount;
            this.wordCount = wordCount;
            this.hasStructure = hasStructure;
        }

        public int getCharCount() { return charCount; }
        public int getLineCount() { return lineCount; }
        public int getWordCount() { return wordCount; }
        public boolean hasStructure() { return hasStructure; }

        @Override
        public String toString() {
            return String.format("統計: %d 字元, %d 行, %d 字詞, 結構化: %s",
                    charCount, lineCount, wordCount, hasStructure ? "是" : "否");
        }
    }

    // === 私有輔助方法 ===

    /**
     * 建立檔案完整路徑
     */
    private String buildFilePath(ExampleType type) {
        return Paths.get(basePath, type.getDefaultFileName()).toString();
    }
}