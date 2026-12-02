package Karate.tools;

import FileChooser.MultiFileChooser.FileData;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * Karate 檔案保存器 v2.2
 *
 * v2.2 修正：對應 TestCaseVerification v3.0 的實際 inner class API
 *
 * TestCaseVerification 實際存在的 inner class：
 *   - ValidationResult          → isSuccess(), getErrorReport(), getScenarioErrors()
 *   - ComprehensiveVerificationResult → isAllTestsPassed(), getSummaryReport(), getIssues()
 *   - ExecutionValidationResult → isSuccess(), getErrorReport(), getExecutionResult()
 *
 * 已移除（不存在）：
 *   - QualityAssuranceResult         → 刪除對應方法
 *   - EnhancedQualityAssuranceResult → 刪除對應方法
 *   - ComprehensiveVerificationResult.getOriginalContent()  → 不存在
 *   - ComprehensiveVerificationResult.isOverallSuccess()    → 改用 isAllTestsPassed()
 */
public class KarateFileSaver {

    // ════════════════════════════════════════════════════════════════════════
    // 配置類
    // ════════════════════════════════════════════════════════════════════════

    public static class SaveConfig {
        private String outputDirectory = "output/karate";
        private boolean useTimestamp = true;
        private String timestampFormat = "yyyyMMdd_HHmmss";
        private boolean createSubDirectory = false;
        private String subDirectoryName = "karate-tests";
        private FileNamingStrategy namingStrategy = FileNamingStrategy.FEATURE_NAME_WITH_TIMESTAMP;

        public String getOutputDirectory()                  { return outputDirectory; }
        public void setOutputDirectory(String v)            { this.outputDirectory = v; }
        public boolean isUseTimestamp()                     { return useTimestamp; }
        public void setUseTimestamp(boolean v)              { this.useTimestamp = v; }
        public String getTimestampFormat()                  { return timestampFormat; }
        public void setTimestampFormat(String v)            { this.timestampFormat = v; }
        public boolean isCreateSubDirectory()               { return createSubDirectory; }
        public void setCreateSubDirectory(boolean v)        { this.createSubDirectory = v; }
        public String getSubDirectoryName()                 { return subDirectoryName; }
        public void setSubDirectoryName(String v)           { this.subDirectoryName = v; }
        public FileNamingStrategy getNamingStrategy()       { return namingStrategy; }
        public void setNamingStrategy(FileNamingStrategy v) { this.namingStrategy = v; }
    }

    public enum FileNamingStrategy {
        FEATURE_NAME_ONLY,
        FEATURE_NAME_WITH_TIMESTAMP,
        TIMESTAMP_ONLY,
        NUMBERED_SEQUENCE,
        CUSTOM
    }

    // ════════════════════════════════════════════════════════════════════════
    // 結果類
    // ════════════════════════════════════════════════════════════════════════

    public static class SaveResult {
        private final List<SavedFile> savedFiles;
        private final boolean success;
        private final String message;
        private final int successCount;
        private final int failureCount;
        private final List<String> extractorWarnings;

        public SaveResult(List<SavedFile> savedFiles, boolean success, String message) {
            this(savedFiles, success, message, new ArrayList<>());
        }

        public SaveResult(List<SavedFile> savedFiles, boolean success, String message,
                          List<String> extractorWarnings) {
            this.savedFiles = savedFiles != null ? savedFiles : new ArrayList<>();
            this.success = success;
            this.message = message;
            this.extractorWarnings = extractorWarnings != null ? extractorWarnings : new ArrayList<>();
            this.successCount = (int) this.savedFiles.stream().filter(SavedFile::isSuccess).count();
            this.failureCount = this.savedFiles.size() - this.successCount;
        }

        public List<SavedFile> getSavedFiles()     { return savedFiles; }
        public boolean isSuccess()                 { return success; }
        public String getMessage()                 { return message; }
        public int getSuccessCount()               { return successCount; }
        public int getFailureCount()               { return failureCount; }
        public List<String> getExtractorWarnings() { return extractorWarnings; }
        public boolean hasWarnings()               { return !extractorWarnings.isEmpty(); }
    }

    public static class SavedFile {
        private final String fileName;
        private final String fullPath;
        private final boolean success;
        private final String errorMessage;
        private final long fileSize;
        private final boolean wasContentCleaned;

        public SavedFile(String fileName, String fullPath, boolean success,
                         String errorMessage, long fileSize, boolean wasContentCleaned) {
            this.fileName = fileName;
            this.fullPath = fullPath;
            this.success = success;
            this.errorMessage = errorMessage;
            this.fileSize = fileSize;
            this.wasContentCleaned = wasContentCleaned;
        }

        public String getFileName()        { return fileName; }
        public String getFullPath()        { return fullPath; }
        public boolean isSuccess()         { return success; }
        public String getErrorMessage()    { return errorMessage; }
        public long getFileSize()          { return fileSize; }
        public boolean wasContentCleaned() { return wasContentCleaned; }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 欄位 & 建構子
    // ════════════════════════════════════════════════════════════════════════

    private final SaveConfig config;
    private final KarateContentExtractor extractor;

    public KarateFileSaver() {
        this.config = new SaveConfig();
        this.extractor = new KarateContentExtractor();
    }

    public KarateFileSaver(SaveConfig config) {
        this.config = config != null ? config : new SaveConfig();
        this.extractor = new KarateContentExtractor();
    }

    public KarateFileSaver(SaveConfig config, KarateContentExtractor extractor) {
        this.config = config != null ? config : new SaveConfig();
        this.extractor = extractor != null ? extractor : new KarateContentExtractor();
    }

    // ════════════════════════════════════════════════════════════════════════
    // 從 TestCaseVerification 結果保存
    // （對應 TestCaseVerification v3.0 實際存在的 inner class）
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 從 ValidationResult 保存（Phase1 語法驗證 或 Phase2 執行驗證）
     * 使用 content 參數傳入要保存的 feature 內容，
     * ValidationResult 本身只記錄是否通過，不含 feature 內容。
     */
    public SaveResult saveFromValidationResult(
            TestCaseVerification.ValidationResult validationResult,
            String karateContent,
            List<FileData> originalFiles) {

        if (validationResult == null)
            return new SaveResult(null, false, "ValidationResult 為空");
        if (karateContent == null || karateContent.trim().isEmpty())
            return new SaveResult(null, false, "Karate 內容為空");

        String desc = String.format("ValidationResult（%s）",
                validationResult.isSuccess() ? "驗證通過" : "驗證失敗");
        return saveFromContent(karateContent, originalFiles, desc);
    }

    /**
     * 從 ExecutionValidationResult 保存
     * 使用 content 參數傳入要保存的 feature 內容。
     */
    public SaveResult saveFromExecutionValidationResult(
            TestCaseVerification.ExecutionValidationResult executionResult,
            String karateContent,
            List<FileData> originalFiles) {

        if (executionResult == null)
            return new SaveResult(null, false, "ExecutionValidationResult 為空");
        if (karateContent == null || karateContent.trim().isEmpty())
            return new SaveResult(null, false, "Karate 內容為空");

        String desc = String.format("ExecutionValidationResult（%s）",
                executionResult.isSuccess() ? "執行通過" : "執行失敗");
        return saveFromContent(karateContent, originalFiles, desc);
    }

    /**
     * 從 ComprehensiveVerificationResult 保存
     * ComprehensiveVerificationResult 只有 isAllTestsPassed() / getSummaryReport() / getIssues()，
     * 不含 feature 內容，故需額外傳入 karateContent。
     */
    public SaveResult saveFromComprehensiveVerificationResult(
            TestCaseVerification.ComprehensiveVerificationResult verificationResult,
            String karateContent,
            List<FileData> originalFiles) {

        if (verificationResult == null)
            return new SaveResult(null, false, "ComprehensiveVerificationResult 為空");
        if (karateContent == null || karateContent.trim().isEmpty())
            return new SaveResult(null, false, "Karate 內容為空");

        String desc = String.format("ComprehensiveVerificationResult（%s）",
                verificationResult.isAllTestsPassed() ? "全部通過" : "需要改進");
        return saveFromContent(karateContent, originalFiles, desc);
    }

    // ════════════════════════════════════════════════════════════════════════
    // 通用保存入口
    // ════════════════════════════════════════════════════════════════════════

    /** 從 AI 回應直接保存 */
    public SaveResult saveFromAiResponse(String aiResponse, List<FileData> originalFiles) {
        return saveFromContent(aiResponse, originalFiles, "AI回應");
    }

    /** 從任意內容保存（使用 KarateContentExtractor 提取） */
    public SaveResult saveFromContent(String content, List<FileData> originalFiles, String contentSource) {
        if (content == null || content.trim().isEmpty())
            return new SaveResult(null, false, "內容為空無法保存");

        KarateContentExtractor.ExtractionResult extractionResult =
                extractor.extractKarateFeatures(content, true);

        if (!extractionResult.isSuccess())
            return new SaveResult(null, false,
                    String.format("無法從 %s 中提取有效的Karate內容: %s",
                            contentSource, extractionResult.getMessage()),
                    extractionResult.getWarnings());

        return saveKarateFeatures(extractionResult.getFeatures(), originalFiles,
                extractionResult.getWarnings());
    }

    /** 保存單一 KarateFeature */
    public SaveResult saveKarateFeature(KarateContentExtractor.KarateFeature feature) {
        List<KarateContentExtractor.KarateFeature> list = new ArrayList<>();
        list.add(feature);
        return saveKarateFeatures(list);
    }

    /** 保存多個 KarateFeature */
    public SaveResult saveKarateFeatures(List<KarateContentExtractor.KarateFeature> features) {
        return saveKarateFeatures(features, null, new ArrayList<>());
    }

    /** 保存多個 KarateFeature，帶原始檔案資訊 */
    public SaveResult saveKarateFeatures(List<KarateContentExtractor.KarateFeature> features,
                                         List<FileData> originalFiles) {
        return saveKarateFeatures(features, originalFiles, new ArrayList<>());
    }

    // ════════════════════════════════════════════════════════════════════════
    // 內部實作
    // ════════════════════════════════════════════════════════════════════════

    private SaveResult saveKarateFeatures(List<KarateContentExtractor.KarateFeature> features,
                                          List<FileData> originalFiles,
                                          List<String> extractorWarnings) {
        if (features == null || features.isEmpty())
            return new SaveResult(null, false, "沒有要保存的 Karate Feature", extractorWarnings);

        String outputDirectory = determineOutputDirectory(originalFiles);
        String timestamp = generateTimestamp();
        List<SavedFile> savedFiles = new ArrayList<>();

        try {
            Path outputDir = createOutputDirectory(outputDirectory);
            for (int i = 0; i < features.size(); i++) {
                KarateContentExtractor.KarateFeature feature = features.get(i);
                String fileName = generateFileName(feature, i + 1, timestamp);
                savedFiles.add(saveIndividualFile(outputDir, fileName,
                        feature.getContent(), feature.wasContentCleaned()));
            }
        } catch (IOException e) {
            return new SaveResult(savedFiles, false,
                    "創建輸出目錄失敗: " + e.getMessage(), extractorWarnings);
        }

        int successCount = (int) savedFiles.stream().filter(SavedFile::isSuccess).count();
        String message = String.format("保存完成：成功 %d 個，失敗 %d 個。輸出目錄：%s",
                successCount, savedFiles.size() - successCount, outputDirectory);

        return new SaveResult(savedFiles, successCount > 0, message, extractorWarnings);
    }

    private String determineOutputDirectory(List<FileData> originalFiles) {
        if (config.getOutputDirectory() != null &&
                !config.getOutputDirectory().equals("output/karate"))
            return config.getOutputDirectory();

        if (originalFiles != null && !originalFiles.isEmpty()) {
            try {
                Path parent = Paths.get(originalFiles.get(0).getFilePath()).getParent();
                if (parent != null) return parent.toString();
            } catch (Exception e) {
                System.err.println("  無法確定原始檔案目錄，使用預設目錄: " + e.getMessage());
            }
        }
        return config.getOutputDirectory();
    }

    private Path createOutputDirectory(String baseDirectory) throws IOException {
        Path outputDir = Paths.get(baseDirectory);
        if (config.isCreateSubDirectory())
            outputDir = outputDir.resolve(config.getSubDirectoryName());
        if (!Files.exists(outputDir))
            Files.createDirectories(outputDir);
        return outputDir;
    }

    private String generateFileName(KarateContentExtractor.KarateFeature feature,
                                    int index, String timestamp) {
        String baseName = feature.getCleanFileName();
        if (baseName == null || baseName.trim().isEmpty())
            baseName = "GeneratedTest_" + index;

        switch (config.getNamingStrategy()) {
            case FEATURE_NAME_ONLY:     return baseName + ".feature";
            case TIMESTAMP_ONLY:        return timestamp + ".feature";
            case NUMBERED_SEQUENCE:     return String.format("Test_%03d.feature", index);
            case CUSTOM:
            case FEATURE_NAME_WITH_TIMESTAMP:
            default:
                return config.isUseTimestamp()
                        ? baseName + "_" + timestamp + ".feature"
                        : baseName + ".feature";
        }
    }

    private String generateTimestamp() {
        if (!config.isUseTimestamp()) return "";
        return new SimpleDateFormat(config.getTimestampFormat()).format(new Date());
    }

    private SavedFile saveIndividualFile(Path outputDir, String fileName,
                                         String content, boolean wasContentCleaned) {
        try {
            Path filePath = outputDir.resolve(fileName);
            Files.write(filePath, content.getBytes("UTF-8"),
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);

            long fileSize = Files.size(filePath);
            String mark = wasContentCleaned ? " [已清理]" : "";
            System.out.println("    " + fileName + mark +
                    " 已保存至：" + filePath + " (" + fileSize + " bytes)");

            return new SavedFile(fileName, filePath.toString(), true, null, fileSize, wasContentCleaned);
        } catch (IOException e) {
            String err = "保存失敗: " + e.getMessage();
            System.err.println("    " + fileName + " - " + err);
            return new SavedFile(fileName, "", false, err, 0, false);
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 配置更新
    // ════════════════════════════════════════════════════════════════════════

    public void updateConfig(SaveConfig newConfig) {
        if (newConfig == null) return;
        config.setOutputDirectory(newConfig.getOutputDirectory());
        config.setUseTimestamp(newConfig.isUseTimestamp());
        config.setTimestampFormat(newConfig.getTimestampFormat());
        config.setCreateSubDirectory(newConfig.isCreateSubDirectory());
        config.setSubDirectoryName(newConfig.getSubDirectoryName());
        config.setNamingStrategy(newConfig.getNamingStrategy());
    }

    public void updateExtractorConfig(boolean enableAdvancedCleaning, boolean strictValidation) {
        extractor.setEnableAdvancedCleaning(enableAdvancedCleaning);
        extractor.setStrictValidation(strictValidation);
    }

    public SaveConfig getConfig()                { return config; }
    public KarateContentExtractor getExtractor() { return extractor; }

    // ════════════════════════════════════════════════════════════════════════
    // 靜態 Builder
    // ════════════════════════════════════════════════════════════════════════

    public static class ConfigBuilder {

        public static SaveConfig defaultConfig() { return new SaveConfig(); }

        public static SaveConfig withOutputDirectory(String directory) {
            SaveConfig c = new SaveConfig();
            c.setOutputDirectory(directory);
            return c;
        }

        public static SaveConfig withSubDirectory(String subDirName) {
            SaveConfig c = new SaveConfig();
            c.setCreateSubDirectory(true);
            c.setSubDirectoryName(subDirName);
            return c;
        }

        public static SaveConfig withoutTimestamp() {
            SaveConfig c = new SaveConfig();
            c.setUseTimestamp(false);
            c.setNamingStrategy(FileNamingStrategy.FEATURE_NAME_ONLY);
            return c;
        }

        public static SaveConfig numberedSequence() {
            SaveConfig c = new SaveConfig();
            c.setNamingStrategy(FileNamingStrategy.NUMBERED_SEQUENCE);
            return c;
        }
    }
}