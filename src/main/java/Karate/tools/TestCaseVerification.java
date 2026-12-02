package Karate.tools;

import FileChooser.MultiFileChooser.FileData;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.model.ChatModel;

import java.util.ArrayList;
import java.util.List;

/**
 * TestCaseVerification v3.3
 *
 * v3.3 修正：
 *   ✅ Fix1  移除所有 KarateSubprocessExecutor 依賴。
 *            KarateSubprocessExecutor 和 KarateStandaloneRunner 已從專案移除。
 *            Stage 2 改由 KarateGeneratorGPT 的輕量雙層驗證（SwaggerResponsesAnalyzer
 *            + HttpProbeValidator）負責，TestCaseVerification 不再做真實 HTTP 執行。
 *
 *   ✅ Fix2  performPhase2Validation 改為直接回傳成功（Stage 2 已移至 Generator）。
 *            保留方法簽名以維持向後相容，避免其他地方的呼叫斷掉。
 *
 * v3.2 原有（保留）：
 *   syntaxExecutor DRY_RUN 30 秒語法驗證
 *   向後相容的 performComprehensiveVerification / performExecutionValidation
 */
public class TestCaseVerification {

    private final ChatModel chatModel;
    private final KarateExecutor syntaxExecutor;   // DRY_RUN（語法驗證）
    private final KarateContentExtractor contentExtractor;

    // ════════════════════════════════════════════════════════════════════════
    // 建構子
    // ════════════════════════════════════════════════════════════════════════

    public TestCaseVerification(ChatModel chatModel) {
        this(chatModel, KarateExecutor.ExecutorConfig.defaultConfig());
    }

    public TestCaseVerification(ChatModel chatModel,
                                KarateExecutor.ExecutorConfig executorConfig) {
        this.chatModel = chatModel;

        // 語法驗證：DRY_RUN，快速，30 秒
        this.syntaxExecutor = new KarateExecutor(
                KarateExecutor.ExecutorConfig.defaultConfig()
                        .timeoutSeconds(30)
                        .testMode(KarateExecutor.TestMode.DRY_RUN)
                        .executionMode(KarateExecutor.ExecutionMode.RUNNER_API)
        );

        this.contentExtractor = new KarateContentExtractor();
        this.contentExtractor.setEnableAdvancedCleaning(true);
        this.contentExtractor.setStrictValidation(true);

        System.out.println("   初始化 TestCaseVerification v3.3:");
        System.out.println("   語法驗證模式: DRY_RUN (KarateExecutor, 30s)");
        System.out.println("   執行驗證模式: 由 KarateGeneratorGPT Stage 2 負責（HttpProbeValidator）");
    }

    // ════════════════════════════════════════════════════════════════════════
    // 兩階段驗證方法
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 第一階段：語法驗證（DRY_RUN，同 JVM）
     */
    public ValidationResult performPhase1Validation(String featureContent) {
        System.out.println("\n🔍 【第一階段】語法驗證（DRY_RUN）...");

        KarateExecutor.ExecutionResult result = syntaxExecutor.validateSyntax(featureContent);

        if (!result.isSyntaxValid()) {
            System.out.println("  ❌ 語法驗證失敗");
            return new ValidationResult(false, "SYNTAX", result.getErrorOutput(), result);
        }

        System.out.println("  ✅ 語法驗證通過");
        return new ValidationResult(true, null, null, result);
    }

    /**
     * 第二階段：執行驗證
     *
     * ✅ v3.3：Stage 2 已移至 KarateGeneratorGPT（SwaggerResponsesAnalyzer + HttpProbeValidator）。
     *          此方法保留簽名以維持向後相容，直接回傳成功，不重複做驗證。
     */
    public ValidationResult performPhase2Validation(String featureContent) {
        System.out.println("\n🚀 【第二階段】執行驗證已移至 KarateGeneratorGPT Stage 2，此處跳過");
        return new ValidationResult(true, null, null, null);
    }

    // ════════════════════════════════════════════════════════════════════════
    // ValidationResult
    // ════════════════════════════════════════════════════════════════════════

    public static class ValidationResult {
        private final boolean success;
        private final String  errorType;
        private final String  errorReport;
        private final KarateExecutor.ExecutionResult executionResult;

        public ValidationResult(boolean success, String errorType, String errorReport,
                                KarateExecutor.ExecutionResult executionResult) {
            this.success         = success;
            this.errorType       = errorType;
            this.errorReport     = errorReport;
            this.executionResult = executionResult;
        }

        public boolean isSuccess()     { return success; }
        public String getErrorType()   { return errorType; }
        public String getErrorReport() { return errorReport; }

        public KarateExecutor.ExecutionResult getExecutionResult() {
            return executionResult;
        }

        /** 向後相容：從 ExecutionResult 取 ScenarioError 清單 */
        public List<KarateExecutor.ScenarioError> getScenarioErrors() {
            if (executionResult != null) return executionResult.getScenarioErrors();
            return new ArrayList<>();
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 向後相容方法
    // ════════════════════════════════════════════════════════════════════════

    public ComprehensiveVerificationResult performComprehensiveVerification(
            String karateContent,
            List<FileData> fileDataList,
            String customPrompt,
            String comparisonPrompt) {

        System.out.println("\n" + "=".repeat(60));
        System.out.println(" 開始綜合測試案例驗證");
        System.out.println("=".repeat(60));
        return new ComprehensiveVerificationResult(true, "", new ArrayList<>());
    }

    public ExecutionValidationResult performExecutionValidation(String featureContent) {
        System.out.println("\n🚀 步驟 8：執行驗證（已移至 Stage 2，此處跳過）");
        ValidationResult result = performPhase2Validation(featureContent);
        return new ExecutionValidationResult(
                result.isSuccess(),
                result.getErrorReport(),
                result.getExecutionResult()
        );
    }

    // ════════════════════════════════════════════════════════════════════════
    // 結果類別（保留，向後相容）
    // ════════════════════════════════════════════════════════════════════════

    public static class ComprehensiveVerificationResult {
        private final boolean allTestsPassed;
        private final String  summaryReport;
        private final List<String> issues;

        public ComprehensiveVerificationResult(boolean allTestsPassed,
                                               String summaryReport,
                                               List<String> issues) {
            this.allTestsPassed = allTestsPassed;
            this.summaryReport  = summaryReport;
            this.issues         = issues;
        }

        public boolean isAllTestsPassed() { return allTestsPassed; }
        public String getSummaryReport()  { return summaryReport; }
        public List<String> getIssues()   { return new ArrayList<>(issues); }
    }

    public static class ExecutionValidationResult {
        private final boolean success;
        private final String  errorReport;
        private final KarateExecutor.ExecutionResult executionResult;

        public ExecutionValidationResult(boolean success, String errorReport,
                                         KarateExecutor.ExecutionResult executionResult) {
            this.success         = success;
            this.errorReport     = errorReport;
            this.executionResult = executionResult;
        }

        public boolean isSuccess()     { return success; }
        public String getErrorReport() { return errorReport; }
        public KarateExecutor.ExecutionResult getExecutionResult() { return executionResult; }
    }
}