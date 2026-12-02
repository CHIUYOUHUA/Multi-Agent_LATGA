package Karate;

import FileChooser.MultiFileChooser.FileData;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.ai.chat.model.ChatModel;

import Karate.tools.KarateFileSaver;
import Karate.tools.KarateContentExtractor;
import Karate.tools.KarateExecutor;
import Karate.tools.TestCaseVerification;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Karate檔案合併服務 v2.1
 *
 * v2.1 修正：對應 TestCaseVerification v3.0 實際 API
 * - AnalysisResult      → ValidationResult
 * - performStaticAnalysis() → performPhase1Validation()
 * - isCompliant()       → isSuccess()
 * - getFailedItems()    → getScenarioErrors() mapped to strings
 */
@Service
public class KarateMerger {

    private final KarateContentExtractor contentExtractor;
    private final KarateExecutor executor;
    private final TestCaseVerification verificationService;
    private final KarateFileSaver fileSaver;

    // ════════════════════════════════════════════════════════════════════════
    // MergeConfig
    // ════════════════════════════════════════════════════════════════════════

    public static class MergeConfig {
        private String mergedFeatureName = "MergedFeature";
        private String mergedFeatureDescription = "Merged from multiple Karate files";
        private boolean enableScenarioRenumbering = false;
        private boolean enableQualityCheck = true;
        private boolean enableSyntaxValidation = true;
        private boolean preserveOriginalComments = true;
        private boolean mergeDuplicateBackgrounds = true;
        private ScenarioNamingStrategy scenarioNamingStrategy = ScenarioNamingStrategy.KEEP_ORIGINAL;
        private ConflictResolutionStrategy conflictResolution = ConflictResolutionStrategy.MERGE_ALL;

        public String getMergedFeatureName()                         { return mergedFeatureName; }
        public void setMergedFeatureName(String v)                   { this.mergedFeatureName = v; }
        public String getMergedFeatureDescription()                  { return mergedFeatureDescription; }
        public void setMergedFeatureDescription(String v)            { this.mergedFeatureDescription = v; }
        public boolean isEnableScenarioRenumbering()                 { return enableScenarioRenumbering; }
        public void setEnableScenarioRenumbering(boolean v)          { this.enableScenarioRenumbering = v; }
        public boolean isEnableQualityCheck()                        { return enableQualityCheck; }
        public void setEnableQualityCheck(boolean v)                 { this.enableQualityCheck = v; }
        public boolean isEnableSyntaxValidation()                    { return enableSyntaxValidation; }
        public void setEnableSyntaxValidation(boolean v)             { this.enableSyntaxValidation = v; }
        public boolean isPreserveOriginalComments()                  { return preserveOriginalComments; }
        public void setPreserveOriginalComments(boolean v)           { this.preserveOriginalComments = v; }
        public boolean isMergeDuplicateBackgrounds()                 { return mergeDuplicateBackgrounds; }
        public void setMergeDuplicateBackgrounds(boolean v)          { this.mergeDuplicateBackgrounds = v; }
        public ScenarioNamingStrategy getScenarioNamingStrategy()    { return scenarioNamingStrategy; }
        public void setScenarioNamingStrategy(ScenarioNamingStrategy v){ this.scenarioNamingStrategy = v; }
        public ConflictResolutionStrategy getConflictResolution()    { return conflictResolution; }
        public void setConflictResolution(ConflictResolutionStrategy v){ this.conflictResolution = v; }

        public static MergeConfig defaultConfig() { return new MergeConfig(); }

        public static MergeConfig quickMerge() {
            MergeConfig c = new MergeConfig();
            c.setEnableQualityCheck(false);
            c.setEnableSyntaxValidation(false);
            return c;
        }
    }

    public enum ScenarioNamingStrategy {
        KEEP_ORIGINAL,
        KEEP_ORIGINAL_WITH_PREFIX,
        RENUMBER_SEQUENTIALLY,
        COMBINE_WITH_SOURCE_INFO
    }

    public enum ConflictResolutionStrategy {
        MERGE_ALL,
        FIRST_FILE_PRIORITY,
        SECOND_FILE_PRIORITY,
        INTERACTIVE_RESOLVE
    }

    // ════════════════════════════════════════════════════════════════════════
    // MergeResult
    // 使用 TestCaseVerification.ValidationResult 取代原本不存在的 AnalysisResult
    // ════════════════════════════════════════════════════════════════════════

    public static class MergeResult {
        private final String mergedContent;
        private final boolean success;
        private final String message;
        private final List<String> warnings;
        private final List<String> errors;
        private final MergeStatistics statistics;
        private final KarateExecutor.ExecutionResult syntaxValidationResult;
        private final TestCaseVerification.ValidationResult qualityAssuranceResult;

        public MergeResult(Builder builder) {
            this.mergedContent = builder.mergedContent;
            this.success = builder.success;
            this.message = builder.message;
            this.warnings = Collections.unmodifiableList(builder.warnings);
            this.errors = Collections.unmodifiableList(builder.errors);
            this.statistics = builder.statistics;
            this.syntaxValidationResult = builder.syntaxValidationResult;
            this.qualityAssuranceResult = builder.qualityAssuranceResult;
        }

        public String getMergedContent()                                     { return mergedContent; }
        public boolean isSuccess()                                           { return success; }
        public String getMessage()                                           { return message; }
        public List<String> getWarnings()                                    { return warnings; }
        public List<String> getErrors()                                      { return errors; }
        public MergeStatistics getStatistics()                               { return statistics; }
        public KarateExecutor.ExecutionResult getSyntaxValidationResult()    { return syntaxValidationResult; }
        public TestCaseVerification.ValidationResult getQualityAssuranceResult() { return qualityAssuranceResult; }
        public boolean hasWarnings()                                         { return !warnings.isEmpty(); }
        public boolean hasErrors()                                           { return !errors.isEmpty(); }

        public String getSummary() {
            StringBuilder sb = new StringBuilder();
            sb.append(" 合併結果摘要:\n");
            sb.append(String.format("   狀態: %s\n", success ? " 成功" : " 失敗"));
            if (statistics != null) {
                sb.append(String.format("   總Scenario數: %d\n", statistics.getTotalScenarios()));
                sb.append(String.format("   合併來源: %d個檔案\n", statistics.getSourceFileCount()));
            }
            if (hasWarnings()) sb.append(String.format("   警告: %d個\n", warnings.size()));
            if (hasErrors())   sb.append(String.format("   錯誤: %d個\n", errors.size()));
            sb.append(String.format("   訊息: %s", message));
            return sb.toString();
        }

        public static class Builder {
            private String mergedContent = "";
            private boolean success = false;
            private String message = "";
            private List<String> warnings = new ArrayList<>();
            private List<String> errors = new ArrayList<>();
            private MergeStatistics statistics;
            private KarateExecutor.ExecutionResult syntaxValidationResult;
            private TestCaseVerification.ValidationResult qualityAssuranceResult;

            public Builder mergedContent(String v)                               { mergedContent = v; return this; }
            public Builder success(boolean v)                                    { success = v; return this; }
            public Builder message(String v)                                     { message = v; return this; }
            public Builder addWarning(String v)                                  { warnings.add(v); return this; }
            public Builder addError(String v)                                    { errors.add(v); return this; }
            public Builder statistics(MergeStatistics v)                         { statistics = v; return this; }
            public Builder syntaxValidationResult(KarateExecutor.ExecutionResult v){ syntaxValidationResult = v; return this; }
            public Builder qualityAssuranceResult(TestCaseVerification.ValidationResult v){ qualityAssuranceResult = v; return this; }
            public MergeResult build()                                           { return new MergeResult(this); }
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // MergeStatistics
    // ════════════════════════════════════════════════════════════════════════

    public static class MergeStatistics {
        private final int sourceFileCount;
        private final int totalScenarios;
        private final int mergedBackgrounds;
        private final int duplicatesSolved;
        private final Map<String, Integer> scenariosBySource;

        public MergeStatistics(int sourceFileCount, int totalScenarios, int mergedBackgrounds,
                               int duplicatesSolved, Map<String, Integer> scenariosBySource) {
            this.sourceFileCount = sourceFileCount;
            this.totalScenarios = totalScenarios;
            this.mergedBackgrounds = mergedBackgrounds;
            this.duplicatesSolved = duplicatesSolved;
            this.scenariosBySource = scenariosBySource != null ? new HashMap<>(scenariosBySource) : new HashMap<>();
        }

        public int getSourceFileCount()               { return sourceFileCount; }
        public int getTotalScenarios()                { return totalScenarios; }
        public int getMergedBackgrounds()             { return mergedBackgrounds; }
        public int getDuplicatesSolved()              { return duplicatesSolved; }
        public Map<String, Integer> getScenariosBySource() { return new HashMap<>(scenariosBySource); }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 建構子
    // ════════════════════════════════════════════════════════════════════════

    public KarateMerger() {
        this.contentExtractor = new KarateContentExtractor();
        this.executor = new KarateExecutor(KarateExecutor.ExecutorConfig.standardCheck());
        this.verificationService = null;
        this.fileSaver = new KarateFileSaver();
    }

    @Autowired(required = false)
    public KarateMerger(ChatModel chatModel) {
        this.contentExtractor = new KarateContentExtractor();
        this.executor = new KarateExecutor(KarateExecutor.ExecutorConfig.standardCheck());
        this.verificationService = chatModel != null ? new TestCaseVerification(chatModel) : null;
        this.fileSaver = new KarateFileSaver();
    }

    // ════════════════════════════════════════════════════════════════════════
    // 主要合併方法
    // ════════════════════════════════════════════════════════════════════════

    public MergeResult mergeKarateFiles(String firstFileContent, String secondFileContent) {
        return mergeKarateFiles(firstFileContent, secondFileContent, MergeConfig.defaultConfig());
    }

    public MergeResult mergeKarateFiles(String firstFileContent, String secondFileContent, MergeConfig config) {
        System.out.println("\n" + "=".repeat(60));
        System.out.println(" 開始Karate檔案合併流程");
        System.out.println("=".repeat(60));

        MergeResult.Builder resultBuilder = new MergeResult.Builder();

        try {
            if (!validateInputs(firstFileContent, secondFileContent, resultBuilder))
                return resultBuilder.build();

            List<KarateFeatureInfo> features = extractFeatureInfo(firstFileContent, secondFileContent, resultBuilder);
            if (features.isEmpty())
                return resultBuilder.message("無法提取有效的Karate Feature內容").build();

            String mergedContent = performMerge(features, config, resultBuilder);
            if (mergedContent == null || mergedContent.trim().isEmpty())
                return resultBuilder.message("合併過程產生空內容").build();

            resultBuilder.mergedContent(mergedContent);

            boolean syntaxOk = !config.isEnableSyntaxValidation()
                    || performSyntaxValidation(mergedContent, resultBuilder);

            if (syntaxOk && config.isEnableQualityCheck() && verificationService != null)
                performQualityAssurance(mergedContent, resultBuilder);

            MergeStatistics statistics = generateStatistics(features, mergedContent);
            resultBuilder.statistics(statistics);
            resultBuilder.success(syntaxOk);
            resultBuilder.message(syntaxOk
                    ? "成功合併2個Karate檔案，共" + statistics.getTotalScenarios() + "個Scenario"
                    : "已合併，但結果的語法驗證失敗，請看 errors");

            System.out.println(" 合併完成！");
            return resultBuilder.build();

        } catch (Exception e) {
            System.err.println(" 合併過程發生錯誤：" + e.getMessage());
            return resultBuilder
                    .success(false)
                    .message("合併過程發生錯誤：" + e.getMessage())
                    .addError("系統錯誤：" + e.getMessage())
                    .build();
        }
    }

    public MergeResult mergeKarateFiles(FileData firstFile, FileData secondFile) {
        return mergeKarateFiles(firstFile.getContent(), secondFile.getContent());
    }

    public MergeResult mergeKarateFiles(FileData firstFile, FileData secondFile, MergeConfig config) {
        return mergeKarateFiles(firstFile.getContent(), secondFile.getContent(), config);
    }

    public MergeResult mergeMultipleKarateFiles(List<String> fileContents, MergeConfig config) {
        if (fileContents.size() < 2)
            return new MergeResult.Builder().success(false).message("至少需要兩個檔案進行合併").build();

        String currentMerged = fileContents.get(0);
        MergeResult.Builder result = new MergeResult.Builder();
        MergeResult step = null;
        for (int i = 1; i < fileContents.size(); i++) {
            step = mergeKarateFiles(currentMerged, fileContents.get(i), config);
            step.getWarnings().forEach(result::addWarning);
            if (!step.isSuccess()) return step;
            currentMerged = step.getMergedContent();
        }
        // 呼叫端會直接讀 getStatistics()；最後一步的 Scenario 數就是全部的總數
        int total = step.getStatistics().getTotalScenarios();
        return result.success(true).mergedContent(currentMerged)
                .statistics(new MergeStatistics(fileContents.size(), total, 0, 0, null))
                .message("成功合併" + fileContents.size() + "個檔案，共" + total + "個Scenario").build();
    }

    // ════════════════════════════════════════════════════════════════════════
    // 私有方法
    // ════════════════════════════════════════════════════════════════════════

    private boolean validateInputs(String first, String second, MergeResult.Builder b) {
        if (first == null || first.trim().isEmpty()) {
            b.success(false).message("第一個檔案內容為空").addError("第一個檔案內容不能為空"); return false;
        }
        if (second == null || second.trim().isEmpty()) {
            b.success(false).message("第二個檔案內容為空").addError("第二個檔案內容不能為空"); return false;
        }
        return true;
    }

    private List<KarateFeatureInfo> extractFeatureInfo(String first, String second, MergeResult.Builder b) {
        List<KarateFeatureInfo> features = new ArrayList<>();

        // 合併不修改腳本內容：進階清理會把和 Examples 欄位同名的字改成 <參數>，把正確的步驟改壞
        KarateContentExtractor.ExtractionResult r1 = contentExtractor.extractKarateFeatures(first, false);
        if (r1.isSuccess())
            r1.getFeatures().forEach(f -> features.add(new KarateFeatureInfo(f, "File1")));
        else
            b.addError("第一個檔案提取失敗：" + r1.getMessage());

        KarateContentExtractor.ExtractionResult r2 = contentExtractor.extractKarateFeatures(second, false);
        if (r2.isSuccess())
            r2.getFeatures().forEach(f -> features.add(new KarateFeatureInfo(f, "File2")));
        else
            b.addError("第二個檔案提取失敗：" + r2.getMessage());

        if (r1.hasWarnings()) r1.getWarnings().forEach(b::addWarning);
        if (r2.hasWarnings()) r2.getWarnings().forEach(b::addWarning);

        return features;
    }

    private String performMerge(List<KarateFeatureInfo> features, MergeConfig config, MergeResult.Builder b) {
        StringBuilder merged = new StringBuilder();

        // 保留第一個檔案的原始 Feature 開頭（Feature: 行 + 說明行）
        if (!features.isEmpty()) {
            String firstContent = features.get(0).getFeature().getContent();
            String featureHeader = extractFeatureHeader(firstContent);
            merged.append(featureHeader);
        }
        merged.append("\n");

        // 只保留一個 Background（合併或取第一個）
        List<String> backgrounds = extractBackgrounds(features);
        if (!backgrounds.isEmpty()) {
            if (config.isMergeDuplicateBackgrounds()) {
                merged.append(mergeBackgrounds(backgrounds, b)).append("\n");
            } else {
                merged.append(backgrounds.get(0)).append("\n");
                if (backgrounds.size() > 1) b.addWarning("檢測到多個Background，僅使用第一個");
            }
        }

        List<String> rawScenarios = extractScenarios(features);
        List<String> finalScenarios = deduplicateScenarioNames(rawScenarios, b);
        finalScenarios.forEach(s -> merged.append(s).append("\n\n"));
        return merged.toString();
    }

    /**
     * ✅ 新增：合併後若多個 Scenario / Scenario Outline 共用同一個標題
     *    （例如多個檔案都用了 "auto-generated - positive" 這種通用命名），
     *    幫第 2 個以後的標題自動加上編號尾碼（如 " (2)"、" (3)"）。
     *
     *    這是防呆機制：不管「依標題文字判斷重複而誤刪」的問題實際發生在
     *    這個檔案、還是後續其他驗證/報表工具裡，只要合併輸出的標題本身
     *    保證互不相同，就不會再被任何依賴標題比對的邏輯誤判成重複案例。
     */
    private List<String> deduplicateScenarioNames(List<String> scenarios, MergeResult.Builder b) {
        Map<String, Integer> nameCount = new LinkedHashMap<>();
        List<String> renamedLog = new ArrayList<>();
        List<String> result = new ArrayList<>();

        // 只比對「Scenario:」或「Scenario Outline:」標題那一行，
        // 保留原本的縮排與關鍵字，只改標題文字本身。
        Pattern titleLine = Pattern.compile("^(\\s*)(Scenario(?:\\s+Outline)?:)\\s*(.*)$");

        for (String scenario : scenarios) {
            String[] lines = scenario.split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                Matcher m = titleLine.matcher(lines[i]);
                if (m.matches()) {
                    String indent  = m.group(1);
                    String keyword = m.group(2);
                    String name    = m.group(3).trim();

                    int count = nameCount.merge(name, 1, Integer::sum);
                    if (count > 1) {
                        String newName = name + " (" + count + ")";
                        lines[i] = indent + keyword + " " + newName;
                        renamedLog.add("「" + name + "」→「" + newName + "」");
                    }
                    break; // 一個 Scenario 區塊只有一個標題行，找到就停止往下找
                }
            }
            result.add(String.join("\n", lines));
        }

        if (!renamedLog.isEmpty() && b != null) {
            b.addWarning("偵測到 " + renamedLog.size() +
                    " 個重複的 Scenario 標題，已自動加上編號避免被誤判為重複案例：" +
                    String.join("、", renamedLog));
        }

        return result;
    }

    /**
     * 從原始內容中提取 Feature: 開頭行（含緊接的說明文字，但不含 Background/Scenario）
     */
    private String extractFeatureHeader(String content) {
        StringBuilder header = new StringBuilder();
        String[] lines = content.split("\n", -1);
        for (String line : lines) {
            String trimmed = line.trim();
            // 遇到 Background 或 Scenario 就停止
            if (trimmed.startsWith("Background:") ||
                    trimmed.startsWith("Scenario:") ||
                    trimmed.startsWith("Scenario Outline:") ||
                    trimmed.startsWith("@")) {
                break;
            }
            header.append(line).append("\n");
        }
        return header.toString().stripTrailing();
    }

    private List<String> extractBackgrounds(List<KarateFeatureInfo> features) {
        List<String> backgrounds = new ArrayList<>();
        for (KarateFeatureInfo feature : features) {
            String content = feature.getFeature().getContent();
            String[] lines = content.split("\n", -1);
            boolean inBackground = false;
            StringBuilder bg = new StringBuilder();

            for (String line : lines) {
                String trimmed = line.trim();

                if (!inBackground) {
                    if (trimmed.equals("Background:") || trimmed.startsWith("Background:")) {
                        inBackground = true;
                        bg = new StringBuilder();
                        // 不把 "Background:" 本身加進去，由 mergeBackgrounds 統一加
                    }
                } else {
                    // 遇到 Scenario、tag 或另一個 Background 就停止
                    if (trimmed.startsWith("Scenario:") ||
                            trimmed.startsWith("Scenario Outline:") ||
                            trimmed.startsWith("@") ||
                            trimmed.startsWith("Background:")) {
                        break;
                    }
                    bg.append(line).append("\n");
                }
            }

            if (inBackground && bg.length() > 0) {
                String bgContent = bg.toString().stripTrailing();
                if (!bgContent.isBlank()) {
                    backgrounds.add("Background:\n" + bgContent + "\n");
                }
            }
        }
        return backgrounds;
    }

    private String mergeBackgrounds(List<String> backgrounds, MergeResult.Builder b) {
        if (backgrounds.isEmpty()) return "";
        if (backgrounds.size() == 1) return backgrounds.get(0);

        StringBuilder merged = new StringBuilder("Background:\n");
        List<String> variables = new ArrayList<>(), steps = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String firstUrl = null;

        for (String bg : backgrounds) {
            for (String line : bg.split("\n")) {
                String t = line.trim();
                if (t.isEmpty() || t.equals("Background:") || t.matches("^#\\d+\\s*$")) continue;
                if (!seen.add(t)) continue;             // 兩個檔案常有相同的 * url
                if (t.matches("^(\\*|Given)\\s+url\\b.*")) {
                    // Background 只能有一個基底位址，後面的會蓋掉前面的
                    if (firstUrl != null) {
                        b.addWarning("兩個檔案的 Background url 不同，保留 " + firstUrl + "，略過 " + t);
                        continue;
                    }
                    firstUrl = t;
                }
                if (t.matches("^(Given|When|Then|And|But)\\s+.*")) steps.add("  " + line);
                else variables.add("  " + line);
            }
        }
        variables.forEach(v -> merged.append(v).append("\n"));
        if (!variables.isEmpty() && !steps.isEmpty()) merged.append("\n");
        steps.forEach(s -> merged.append(s).append("\n"));
        return merged.toString();
    }

    /**
     * 直接從各 feature 逐行切割 Scenario，完全不修改腳本內容。
     * 每個 Scenario 包含其上方緊接的 tag 行（@tag）。
     */
    private List<String> extractScenarios(List<KarateFeatureInfo> features) {
        List<String> scenarios = new ArrayList<>();
        for (KarateFeatureInfo fi : features) {
            String content = fi.getFeature().getContent();
            String[] lines = content.split("\n", -1);

            boolean inScenario = false;
            boolean pastBackground = false;
            StringBuilder current = new StringBuilder();
            List<String> pendingTags = new ArrayList<>();

            for (int i = 0; i < lines.length; i++) {
                String line = lines[i];
                String trimmed = line.trim();

                // 跳過 Feature 開頭與 Background 區塊
                if (trimmed.startsWith("Feature:") || trimmed.startsWith("Background:")) {
                    if (inScenario) {
                        String built = current.toString().stripTrailing();
                        if (!built.isBlank()) scenarios.add(built);
                        current = new StringBuilder();
                        inScenario = false;
                    }
                    pastBackground = trimmed.startsWith("Background:");
                    pendingTags.clear();
                    continue;
                }

                // 如果還在 Background 內容裡，跳過（直到遇到 Scenario 或 @tag）
                if (pastBackground) {
                    if (trimmed.startsWith("Scenario:") || trimmed.startsWith("Scenario Outline:") || trimmed.startsWith("@")) {
                        pastBackground = false;
                        // 繼續往下處理這行，不 continue
                    } else {
                        continue;
                    }
                }

                // 遇到新 Scenario：先儲存前一個（原樣，不 strip 內部空行）
                if (trimmed.startsWith("Scenario:") || trimmed.startsWith("Scenario Outline:")) {
                    if (inScenario) {
                        String built = current.toString().stripTrailing();
                        if (!built.isBlank()) scenarios.add(built);
                        current = new StringBuilder();
                    }
                    inScenario = true;
                    // 把 pending tags 加在前面
                    for (String tag : pendingTags) current.append(tag).append("\n");
                    pendingTags.clear();
                    current.append(line).append("\n");
                    continue;
                }

                // tag 行：暫存，等確認是否屬於下一個 Scenario
                if (trimmed.startsWith("@")) {
                    if (inScenario) {
                        String built = current.toString().stripTrailing();
                        if (!built.isBlank()) scenarios.add(built);
                        current = new StringBuilder();
                        inScenario = false;
                    }
                    pendingTags.add(line);
                    continue;
                }

                // 非 Scenario 區段的行（Feature 說明等）跳過
                if (!inScenario) {
                    if (!trimmed.isEmpty()) pendingTags.clear();
                    continue;
                }

                // Scenario 內容行：原樣保留（含空行）
                current.append(line).append("\n");
            }

            // 收尾：儲存最後一個 Scenario
            if (inScenario) {
                String built = current.toString().stripTrailing();
                if (!built.isBlank()) scenarios.add(built);
            }
        }
        return scenarios;
    }

    /** @return 語法是否正確（只檢查語法，不會發送請求） */
    private boolean performSyntaxValidation(String mergedContent, MergeResult.Builder b) {
        System.out.println(" 執行語法驗證...");
        KarateExecutor.ExecutionResult r = executor.validateSyntax(mergedContent, "merged_feature");
        b.syntaxValidationResult(r);
        if (!r.isSyntaxValid()) {
            b.addError("語法驗證失敗");
            r.getSyntaxErrors().forEach(b::addError);
        }
        if (r.hasWarnings()) r.getWarnings().forEach(b::addWarning);
        System.out.println(r.getSummary());
        return r.isSyntaxValid();
    }

    /**
     * 使用 performPhase1Validation()（DRY_RUN 語法驗證）取代原本不存在的 performStaticAnalysis()
     * ValidationResult.isSuccess()   取代 AnalysisResult.isSuccess()
     * ValidationResult.getScenarioErrors() 取代 AnalysisResult.getScenarioErrors().stream().map(e -> e.getScenarioName() + ": " + e.getErrorMessage()).collect(java.util.stream.Collectors.toList())
     */
    private void performQualityAssurance(String mergedContent, MergeResult.Builder b) {
        System.out.println(" 執行質量保證檢查...");
        try {
            TestCaseVerification.ValidationResult result =
                    verificationService.performPhase1Validation(mergedContent);

            b.qualityAssuranceResult(result);

            if (!result.isSuccess()) {
                b.addWarning("質量保證檢查發現問題");
                result.getScenarioErrors().forEach(e ->
                        b.addWarning("QA: " + e.getScenarioName() + ": " + e.getErrorMessage()));
            }
            System.out.println(" 質量保證檢查完成");
        } catch (Exception e) {
            b.addWarning("質量保證檢查失敗：" + e.getMessage());
        }
    }

    private MergeStatistics generateStatistics(List<KarateFeatureInfo> features, String mergedContent) {
        Map<String, Integer> bySource = new HashMap<>();
        for (KarateFeatureInfo fi : features)
            bySource.merge(fi.getSource(), fi.getFeature().getScenarioCount(), Integer::sum);
        int total = bySource.values().stream().mapToInt(Integer::intValue).sum();
        return new MergeStatistics(features.size(), total, 0, 0, bySource);
    }

    // ════════════════════════════════════════════════════════════════════════
    // 輔助類
    // ════════════════════════════════════════════════════════════════════════

    private static class KarateFeatureInfo {
        private final KarateContentExtractor.KarateFeature feature;
        private final String source;
        KarateFeatureInfo(KarateContentExtractor.KarateFeature f, String s) { feature=f; source=s; }
        KarateContentExtractor.KarateFeature getFeature() { return feature; }
        String getSource() { return source; }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 公用便利方法
    // ════════════════════════════════════════════════════════════════════════

    public MergeResult quickMerge(String first, String second) {
        return mergeKarateFiles(first, second, MergeConfig.quickMerge());
    }

    public boolean isReady() { return contentExtractor != null && executor != null; }

    public String getServiceInfo() {
        return " Karate檔案合併服務\n" + "=".repeat(40) + "\n" +
                "內容提取器: " + (contentExtractor != null ? "✅" : "❌") + "\n" +
                "執行器: "     + (executor != null ? "✅" : "❌") + "\n" +
                "驗證服務: "   + (verificationService != null ? "✅" : "❌") + "\n" +
                "檔案保存器: " + (fileSaver != null ? "✅" : "❌") + "\n" +
                "整體狀態: "   + (isReady() ? "✅ 就緒" : "❌ 未就緒") + "\n";
    }
}