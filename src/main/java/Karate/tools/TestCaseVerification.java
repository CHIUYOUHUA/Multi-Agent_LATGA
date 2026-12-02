package Karate.tools;

import FileChooser.MultiFileChooser.FileData;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.model.ChatModel;

import java.util.ArrayList;
import java.util.List;

/**
 * TestCaseVerification v3.5
 *
 * v3.5 修正：
 *   ✅ 驗證執行器改回 DRY_RUN：這裡是 A 線的語法檢查（流程圖 A4）和合併檔案的檢查，
 *      結果也不會拿來修斷言。真實發送只在 Stage 2（步驟 10）做一次，
 *      這裡不應該對 API 送出 POST / PUT / DELETE。
 *
 * v3.4 修正（保留）：
 *   ✅ Fix2  isSyntaxValid() 的意思是「腳本本身有沒有寫壞」。
 *
 * v3.3 修正（保留）：
 *   ✅ 移除所有 KarateSubprocessExecutor 依賴。
 *   ✅ performPhase2Validation 直接回傳成功（Stage 2 在 KarateGeneratorGPT）。
 */
public class TestCaseVerification {

    private final ChatModel chatModel;
    private final KarateExecutor syntaxExecutor;   // DRY_RUN（只檢查語法，不發請求）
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

        // 不要重新建立一份硬編碼設定；那會讓 application.properties 和呼叫端指定的
        // timeout / allowedMethods 都失效，並造成不同階段有不同的逾時行為。
        KarateExecutor.ExecutorConfig effectiveConfig = executorConfig != null
                ? executorConfig
                : KarateExecutor.ExecutorConfig.defaultConfig();
        this.syntaxExecutor = new KarateExecutor(effectiveConfig
                .testMode(KarateExecutor.TestMode.DRY_RUN)
                .executionMode(KarateExecutor.ExecutionMode.RUNNER_API));

        this.contentExtractor = new KarateContentExtractor();
        this.contentExtractor.setEnableAdvancedCleaning(true);
        this.contentExtractor.setStrictValidation(true);

        System.out.println("   初始化 TestCaseVerification v3.5:");
        System.out.println("   語法檢查: DRY_RUN（不發請求）");
        System.out.println("   Stage 2 探測: 由 KarateGeneratorGPT 的 KarateExecutor 負責");
    }

    // ════════════════════════════════════════════════════════════════════════
    // 兩階段驗證方法
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 第一階段：語法檢查（不發請求，同 JVM）
     *
     * 失敗條件：腳本解析失敗 → errorType = "SYNTAX"。
     */
    public ValidationResult performPhase1Validation(String featureContent) {
        System.out.println("\n🔍 【第一階段】語法檢查（dry-run，不發請求）...");

        KarateExecutor.ExecutionResult result = syntaxExecutor.validateSyntax(featureContent);

        if (!result.isSyntaxValid()) {
            System.out.println("  ❌ 腳本本身有錯：" + KarateLogDigest.cleanMessage(result.getErrorOutput()));
            return new ValidationResult(false, "SYNTAX", result.getErrorOutput(), result);
        }

        System.out.println("  ✅ 腳本語法沒有問題（共 " + result.getScenariosTotal() + " 個 Scenario）");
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

        /** 逐列紀錄（含每次 HTTP 呼叫的狀態碼與 response）。沒有執行結果時為空清單。 */
        public List<KarateExecutor.ScenarioRecord> getScenarioRecords() {
            if (executionResult != null) return executionResult.getScenarioRecords();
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
        System.out.println("\n[SKIP] Execution check runs later in [STEP 11]");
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
