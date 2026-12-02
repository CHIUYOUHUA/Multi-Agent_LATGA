package Karate.tools;

import com.intuit.karate.Results;
import com.intuit.karate.Runner;
import com.intuit.karate.RuntimeHook;
import com.intuit.karate.core.FeatureResult;
import com.intuit.karate.core.Scenario;
import com.intuit.karate.core.ScenarioResult;
import com.intuit.karate.core.ScenarioRuntime;
import com.intuit.karate.core.Step;
import com.intuit.karate.core.StepResult;
import com.intuit.karate.http.HttpRequest;
import com.intuit.karate.http.Response;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Karate 測試執行器 v7.0
 *
 * 兩種模式（由 TestMode 決定）：
 *   EXECUTE  真實發送 HTTP 請求，逐列記錄 method / URL / 狀態碼 / response（預設）
 *   DRY_RUN  只檢查語法，不發請求（呼叫端明確指定，或用 standardCheck()/quickCheck()）
 *
 * 想全域切換預設模式：改下面的 DEFAULT_TEST_MODE 即可。
 *
 * EXECUTE 模式的行為：
 *   - 一律 parallel(1)，Scenario 依檔案順序執行（POST 建立 → GET → PUT → DELETE 才不會亂）
 *   - 逾時設定注入 feature 副本的 Background（不依賴 classpath 上的 karate-config.js）
 *   - 以 RuntimeHook 取得實際狀態碼與 response，不解析錯誤訊息字串
 *   - allowedMethods 可限制要真的送出哪些 method；其餘 Scenario 會被略過（SKIPPED）
 *   - 總時間上限用「協作式中止」：時間到之後尚未開始的 Scenario 不再送出
 *   - syntaxValid 只代表「腳本本身有沒有寫壞」（解析失敗、ReferenceError）；
 *     API 回應與斷言不符不會讓 syntaxValid 變 false，改記錄在 scenarioErrors
 */
public class KarateExecutor {

    /** 預設模式。EXECUTE = 真實發送請求；DRY_RUN = 只檢查語法。 */
    private static final TestMode DEFAULT_TEST_MODE = TestMode.EXECUTE;

    private static final String TEMP_DIR_PREFIX = "karate_test_";
    private static final int DEFAULT_TIMEOUT_SECONDS = 30;
    private static final int DEFAULT_EXECUTE_TIMEOUT_SECONDS = 300;
    /**
     * Runner API 若連 beforeScenario 都沒有進入，通常是 classpath / Runner 初始化卡住，
     * 再等待整個 executeTimeout 沒有意義。正常的 feature 在數秒內一定會啟動。
     */
    private static final int RUNNER_STARTUP_TIMEOUT_SECONDS = 25;
    private static final int DEFAULT_MAX_SCENARIOS_FOR_EXECUTION = Integer.MAX_VALUE;
    private final ExecutorConfig config;

    public enum TestMode { DRY_RUN, EXECUTE }
    public enum ExecutionMode { AUTO_DETECT, CLASSPATH, RUNNER_API }

    // ═════════════════════════════════ Config ═════════════════════════════════
    public static class ExecutorConfig {
        private String karateJarPath = "";
        private int timeoutSeconds = DEFAULT_TIMEOUT_SECONDS;
        private boolean cleanupTempFiles = true;
        private boolean verboseOutput = false;
        private String javaCommand = "java";
        private List<String> additionalJvmArgs = new ArrayList<>();
        private ExecutionMode executionMode = ExecutionMode.AUTO_DETECT;
        private TestMode testMode = DEFAULT_TEST_MODE;
        private int maxScenariosForExecution = DEFAULT_MAX_SCENARIOS_FOR_EXECUTION;
        private String reportDir = "target/karate-reports";

        // ── EXECUTE 專用 ──
        private int executeTimeoutSeconds = DEFAULT_EXECUTE_TIMEOUT_SECONDS;
        private Set<String> allowedMethods = new LinkedHashSet<>(
                Arrays.asList("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS"));
        private int connectTimeoutMs = 10_000;
        private int readTimeoutMs = 30_000;
        private long requestDelayMs = 0;
        private int maxBodyChars = 2000;

        public ExecutorConfig() {
            additionalJvmArgs.add("-Xmx512m");
            additionalJvmArgs.add("-Dfile.encoding=UTF-8");
        }

        public ExecutorConfig karateJarPath(String p)             { this.karateJarPath = p; return this; }
        public ExecutorConfig timeoutSeconds(int s)               { this.timeoutSeconds = s; return this; }
        public ExecutorConfig cleanupTempFiles(boolean c)         { this.cleanupTempFiles = c; return this; }
        public ExecutorConfig verboseOutput(boolean v)            { this.verboseOutput = v; return this; }
        public ExecutorConfig javaCommand(String c)               { this.javaCommand = c; return this; }
        public ExecutorConfig addJvmArg(String a)                 { this.additionalJvmArgs.add(a); return this; }
        public ExecutorConfig executionMode(ExecutionMode m)      { this.executionMode = m; return this; }
        public ExecutorConfig testMode(TestMode m)                { this.testMode = m; return this; }
        public ExecutorConfig maxScenariosForExecution(int m)     { this.maxScenariosForExecution = m; return this; }
        public ExecutorConfig reportDir(String d)                 { this.reportDir = d; return this; }

        /** EXECUTE：整次執行的總時間上限（秒），預設 300。 */
        public ExecutorConfig executeTimeoutSeconds(int s)        { this.executeTimeoutSeconds = s; return this; }
        /** EXECUTE：允許真實送出的 HTTP method（預設全部）。不在清單內的 Scenario 會被略過。 */
        public ExecutorConfig allowedMethods(String... ms) {
            this.allowedMethods = new LinkedHashSet<>();
            for (String m : ms) this.allowedMethods.add(m.trim().toUpperCase(Locale.ROOT));
            return this;
        }
        /** EXECUTE：連線逾時（毫秒），預設 10000。 */
        public ExecutorConfig connectTimeoutMs(int ms)            { this.connectTimeoutMs = ms; return this; }
        /** EXECUTE：單次請求讀取逾時（毫秒），預設 30000。 */
        public ExecutorConfig readTimeoutMs(int ms)               { this.readTimeoutMs = ms; return this; }
        /** EXECUTE：兩次請求之間的最短間隔（毫秒），公開 API 節流用，預設 0。 */
        public ExecutorConfig requestDelayMs(long ms)             { this.requestDelayMs = ms; return this; }
        /** EXECUTE：記錄 request / response 內容的最大字元數，預設 2000。 */
        public ExecutorConfig maxBodyChars(int n)                 { this.maxBodyChars = n; return this; }

        public String getKarateJarPath()          { return karateJarPath; }
        public int getTimeoutSeconds()             { return timeoutSeconds; }
        public boolean isCleanupTempFiles()        { return cleanupTempFiles; }
        public boolean isVerboseOutput()           { return verboseOutput; }
        public String getJavaCommand()             { return javaCommand; }
        public List<String> getAdditionalJvmArgs() { return new ArrayList<>(additionalJvmArgs); }
        public ExecutionMode getExecutionMode()    { return executionMode; }
        public TestMode getTestMode()              { return testMode; }
        public int getMaxScenariosForExecution()   { return maxScenariosForExecution; }
        public String getReportDir()               { return reportDir; }
        public int getExecuteTimeoutSeconds()      { return executeTimeoutSeconds; }
        public Set<String> getAllowedMethods()     { return new LinkedHashSet<>(allowedMethods); }
        public int getConnectTimeoutMs()           { return connectTimeoutMs; }
        public int getReadTimeoutMs()              { return readTimeoutMs; }
        public long getRequestDelayMs()            { return requestDelayMs; }
        public int getMaxBodyChars()               { return maxBodyChars; }

        /** 預設設定：模式為 DEFAULT_TEST_MODE（目前是 EXECUTE）。 */
        public static ExecutorConfig defaultConfig() { return new ExecutorConfig(); }

        /** 真實發送請求（明確指定 EXECUTE）。 */
        public static ExecutorConfig realRun() {
            return new ExecutorConfig().testMode(TestMode.EXECUTE);
        }

        /** 快速語法檢查（60 秒，不發請求） */
        public static ExecutorConfig quickCheck() {
            return new ExecutorConfig().timeoutSeconds(60).testMode(TestMode.DRY_RUN);
        }

        /** 標準語法檢查（30 秒，不發請求） */
        public static ExecutorConfig standardCheck() {
            return new ExecutorConfig().timeoutSeconds(30).testMode(TestMode.DRY_RUN);
        }

        /** 向下相容：維持語法檢查（不發請求）。要真實發送請用 realRun()。 */
        public static ExecutorConfig fullTest() {
            return standardCheck();
        }

        /** 向下相容：維持語法檢查（不發請求）。要真實發送請用 realRun()。 */
        public static ExecutorConfig comprehensive() {
            return standardCheck();
        }
    }

    // ═══════════════════════════════ ScenarioError ═══════════════════════════════
    public static class ScenarioError {
        private final String scenarioName;
        private final int scenarioLine;
        private final String errorType;
        private final String errorMessage;
        private final String actualStatus;
        private final String expectedStatus;
        private final String stepText;

        public ScenarioError(String scenarioName, int scenarioLine, String errorType,
                             String errorMessage, String actualStatus, String expectedStatus,
                             String stepText) {
            this.scenarioName   = scenarioName;
            this.scenarioLine   = scenarioLine;
            this.errorType      = errorType;
            this.errorMessage   = errorMessage;
            this.actualStatus   = actualStatus;
            this.expectedStatus = expectedStatus;
            this.stepText       = stepText;
        }

        public String getScenarioName()   { return scenarioName; }
        public int    getScenarioLine()   { return scenarioLine; }
        public String getErrorType()      { return errorType; }
        public String getErrorMessage()   { return errorMessage; }
        public String getActualStatus()   { return actualStatus; }
        public String getExpectedStatus() { return expectedStatus; }
        public String getStepText()       { return stepText; }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder();
            sb.append(String.format("Scenario '%s' (line %d):\n", scenarioName, scenarioLine));
            sb.append(String.format("  Type: %s\n", errorType));
            if (actualStatus   != null) sb.append(String.format("  Actual status: %s\n", actualStatus));
            if (expectedStatus != null) sb.append(String.format("  Expected status: %s\n", expectedStatus));
            if (stepText       != null) sb.append(String.format("  Failed step: %s\n", stepText));
            sb.append(String.format("  Error: %s", errorMessage));
            return sb.toString();
        }
    }

    // ═════════════════════════ HttpCallRecord / ScenarioRecord ═════════════════════════

    /** 一次實際送出的 HTTP 請求與回應（僅 EXECUTE 模式）。 */
    public static class HttpCallRecord {
        private final String method;
        private final String url;
        private final String requestBody;
        private final int status;
        private final long responseTimeMillis;
        private final boolean binary;
        private final long responseBytes;
        private final String responseBody;

        HttpCallRecord(String method, String url, String requestBody, int status,
                       long responseTimeMillis, boolean binary, long responseBytes, String responseBody) {
            this.method = method;
            this.url = url;
            this.requestBody = requestBody;
            this.status = status;
            this.responseTimeMillis = responseTimeMillis;
            this.binary = binary;
            this.responseBytes = responseBytes;
            this.responseBody = responseBody;
        }

        public String  getMethod()             { return method; }
        public String  getUrl()                { return url; }
        public String  getRequestBody()        { return requestBody; }
        public int     getStatus()             { return status; }
        public long    getResponseTimeMillis() { return responseTimeMillis; }
        public boolean isBinary()              { return binary; }
        public long    getResponseBytes()      { return responseBytes; }
        /** 回應內容（二進位回應為 null；過長會被截斷）。 */
        public String  getResponseBody()       { return responseBody; }
    }

    /** 一個 Scenario（Outline 會展開成每個 Examples 列各一筆）的執行紀錄。 */
    public static class ScenarioRecord {
        private String name;
        private int line;
        private boolean outlineExample;
        private int exampleIndex = -1;
        private final Map<String, Object> exampleData = new LinkedHashMap<>();
        private String declaredMethod;
        private List<Integer> assertedStatusCodes = new ArrayList<>();
        private final List<HttpCallRecord> calls = Collections.synchronizedList(new ArrayList<>());
        private volatile boolean finished;
        private boolean passed;
        private boolean skipped;
        private String errorType;
        private String errorMessage;
        private String failedStep;
        private long durationMillis;

        public String  getName()                      { return name; }
        public int     getLine()                      { return line; }
        public boolean isOutlineExample()             { return outlineExample; }
        public int     getExampleIndex()              { return exampleIndex; }
        public Map<String, Object> getExampleData()   { return exampleData; }
        /** 腳本中 `When method xxx` 宣告的 method（大寫）。 */
        public String  getDeclaredMethod()            { return declaredMethod; }
        /** 腳本中 `match [..] contains responseStatus` 的狀態碼集合。 */
        public List<Integer> getAssertedStatusCodes() { return assertedStatusCodes; }
        public List<HttpCallRecord> getCalls()        { return new ArrayList<>(calls); }
        public boolean isPassed()                     { return passed; }
        public boolean isSkipped()                    { return skipped; }
        /** ASSERTION / SCRIPT_ERROR / TIMEOUT / HTTP / SKIPPED_METHOD / SKIPPED_TIME / OTHER；通過時為 null。 */
        public String  getErrorType()                 { return errorType; }
        public String  getErrorMessage()              { return errorMessage; }
        public String  getFailedStep()                { return failedStep; }
        public long    getDurationMillis()            { return durationMillis; }

        /** 最後一次 HTTP 呼叫的實際狀態碼；沒有收到回應時為 null。 */
        public Integer getActualStatus() {
            synchronized (calls) { return calls.isEmpty() ? null : calls.get(calls.size() - 1).getStatus(); }
        }
        /** 實際狀態碼是否在斷言集合內；任一邊不存在時為 null。 */
        public Boolean isStatusInAssertedSet() {
            Integer s = getActualStatus();
            if (s == null || assertedStatusCodes.isEmpty()) return null;
            return assertedStatusCodes.contains(s);
        }
    }

    // ═══════════════════════════════ ExecutionResult ═══════════════════════════════
    public static class ExecutionResult {
        private final boolean syntaxValid;
        private final boolean executionSuccessful;
        private final boolean timedOut;
        private final boolean partialExecution;
        private final String  standardOutput;
        private final String  errorOutput;
        private final String  tempDirectoryPath;
        private final int     exitCode;
        private final long    executionTimeMillis;
        private final List<String>        syntaxErrors;
        private final List<String>        warnings;
        private final List<String>        executionFailures;
        private final ExecutionMode       usedExecutionMode;
        private final TestMode            usedTestMode;
        private final ExecutionResult     dryRunResult;
        private final int                 scenariosPassed;
        private final int                 scenariosFailed;
        private final int                 scenariosTotal;
        private final List<ScenarioError> scenarioErrors;
        private final List<ScenarioRecord> scenarioRecords;

        private ExecutionResult(Builder b) {
            syntaxValid         = b.syntaxValid;
            executionSuccessful = b.executionSuccessful;
            timedOut            = b.timedOut;
            partialExecution    = b.partialExecution;
            standardOutput      = b.standardOutput;
            errorOutput         = b.errorOutput;
            tempDirectoryPath   = b.tempDirectoryPath;
            exitCode            = b.exitCode;
            executionTimeMillis = b.executionTimeMillis;
            syntaxErrors        = Collections.unmodifiableList(new ArrayList<>(b.syntaxErrors));
            warnings            = Collections.unmodifiableList(new ArrayList<>(b.warnings));
            executionFailures   = Collections.unmodifiableList(new ArrayList<>(b.executionFailures));
            usedExecutionMode   = b.usedExecutionMode;
            usedTestMode        = b.usedTestMode;
            dryRunResult        = b.dryRunResult;
            scenariosPassed     = b.scenariosPassed;
            scenariosFailed     = b.scenariosFailed;
            scenariosTotal      = b.scenariosTotal;
            scenarioErrors      = Collections.unmodifiableList(new ArrayList<>(b.scenarioErrors));
            scenarioRecords     = Collections.unmodifiableList(new ArrayList<>(b.scenarioRecords));
        }

        public boolean isSyntaxValid()             { return syntaxValid; }
        public boolean isExecutionSuccessful()     { return executionSuccessful; }
        public boolean isTimedOut()                { return timedOut; }
        public boolean isPartialExecution()        { return partialExecution; }
        /** EXECUTE 模式：每個 HTTP 呼叫一行（Scenario | method url -> 狀態碼 | response）。 */
        public String  getStandardOutput()         { return standardOutput; }
        public String  getErrorOutput()            { return errorOutput; }
        public String  getTempDirectoryPath()      { return tempDirectoryPath; }
        public int     getExitCode()               { return exitCode; }
        public long    getExecutionTimeMillis()    { return executionTimeMillis; }
        public List<String> getSyntaxErrors()      { return syntaxErrors; }
        public List<String> getWarnings()          { return warnings; }
        public List<String> getExecutionFailures() { return executionFailures; }
        public ExecutionMode getUsedExecutionMode(){ return usedExecutionMode; }
        public TestMode      getUsedTestMode()     { return usedTestMode; }
        public ExecutionResult getDryRunResult()   { return dryRunResult; }
        public int getScenariosPassed()            { return scenariosPassed; }
        public int getScenariosFailed()            { return scenariosFailed; }
        public int getScenariosTotal()             { return scenariosTotal; }
        public List<ScenarioError> getScenarioErrors() { return scenarioErrors; }
        /** EXECUTE 模式：逐列紀錄（含每次 HTTP 呼叫的狀態碼與 response）。DRY_RUN 為空清單。 */
        public List<ScenarioRecord> getScenarioRecords() { return scenarioRecords; }
        public boolean hasErrors()   { return !syntaxErrors.isEmpty() || !executionSuccessful || !executionFailures.isEmpty(); }
        public boolean hasWarnings() { return !warnings.isEmpty(); }

        public String getSummary() {
            String mi = String.format("[%s/%s]", usedExecutionMode, usedTestMode);
            if (timedOut) {
                if (partialExecution && !executionFailures.isEmpty())
                    return String.format("Partial results (%d errors) %s", executionFailures.size(), mi);
                return String.format("Timeout (>%ds) %s", executionTimeMillis / 1000, mi);
            }
            if (!syntaxValid) return String.format("Syntax error (%d) %s", syntaxErrors.size(), mi);
            if (executionSuccessful) {
                if (scenariosTotal > 0)
                    return String.format("PASS all:%d (%dms) %s", scenariosTotal, executionTimeMillis, mi);
                return String.format("PASS (%dms) %s", executionTimeMillis, mi);
            }
            return String.format("FAIL pass:%d fail:%d total:%d (%dms) %s",
                    scenariosPassed, scenariosFailed, scenariosTotal, executionTimeMillis, mi);
        }

        public static class Builder {
            boolean syntaxValid=false, executionSuccessful=false, timedOut=false, partialExecution=false;
            String  standardOutput="", errorOutput="", tempDirectoryPath="";
            int exitCode=-1; long executionTimeMillis=0;
            List<String> syntaxErrors=new ArrayList<>(), warnings=new ArrayList<>(), executionFailures=new ArrayList<>();
            ExecutionMode  usedExecutionMode = ExecutionMode.AUTO_DETECT;
            TestMode       usedTestMode      = DEFAULT_TEST_MODE;
            ExecutionResult dryRunResult     = null;
            int scenariosPassed=0, scenariosFailed=0, scenariosTotal=0;
            List<ScenarioError> scenarioErrors = new ArrayList<>();
            List<ScenarioRecord> scenarioRecords = new ArrayList<>();

            public Builder syntaxValid(boolean v)            { syntaxValid=v; return this; }
            public Builder executionSuccessful(boolean v)    { executionSuccessful=v; return this; }
            public Builder timedOut(boolean v)               { timedOut=v; return this; }
            public Builder partialExecution(boolean v)       { partialExecution=v; return this; }
            public Builder standardOutput(String v)          { standardOutput=v; return this; }
            public Builder errorOutput(String v)             { errorOutput=v; return this; }
            public Builder exitCode(int v)                   { exitCode=v; return this; }
            public Builder executionTime(long v)             { executionTimeMillis=v; return this; }
            public Builder addSyntaxError(String v)          { syntaxErrors.add(v); return this; }
            public Builder addWarning(String v)              { warnings.add(v); return this; }
            public Builder tempDirectoryPath(String v)       { tempDirectoryPath=v; return this; }
            public Builder usedExecutionMode(ExecutionMode v){ usedExecutionMode=v; return this; }
            public Builder usedTestMode(TestMode v)          { usedTestMode=v; return this; }
            public Builder dryRunResult(ExecutionResult v)   { dryRunResult=v; return this; }
            public Builder addExecutionFailure(String v)     { executionFailures.add(v); return this; }
            public Builder scenariosPassed(int v)            { scenariosPassed=v; return this; }
            public Builder scenariosFailed(int v)            { scenariosFailed=v; return this; }
            public Builder scenariosTotal(int v)             { scenariosTotal=v; return this; }
            public Builder addScenarioError(ScenarioError v) { scenarioErrors.add(v); return this; }
            public Builder scenarioRecords(List<ScenarioRecord> v) { scenarioRecords=new ArrayList<>(v); return this; }
            public ExecutionResult build()                   { return new ExecutionResult(this); }

            /** 以既有結果為底複製一份（之後可再覆寫個別欄位）。 */
            static Builder from(ExecutionResult r) {
                Builder b = new Builder();
                b.syntaxValid = r.syntaxValid; b.executionSuccessful = r.executionSuccessful;
                b.timedOut = r.timedOut; b.partialExecution = r.partialExecution;
                b.standardOutput = r.standardOutput; b.errorOutput = r.errorOutput;
                b.tempDirectoryPath = r.tempDirectoryPath; b.exitCode = r.exitCode;
                b.executionTimeMillis = r.executionTimeMillis;
                b.syntaxErrors.addAll(r.syntaxErrors); b.warnings.addAll(r.warnings);
                b.executionFailures.addAll(r.executionFailures);
                b.usedExecutionMode = r.usedExecutionMode; b.usedTestMode = r.usedTestMode;
                b.dryRunResult = r.dryRunResult;
                b.scenariosPassed = r.scenariosPassed; b.scenariosFailed = r.scenariosFailed;
                b.scenariosTotal = r.scenariosTotal;
                b.scenarioErrors.addAll(r.scenarioErrors); b.scenarioRecords.addAll(r.scenarioRecords);
                return b;
            }
        }
    }

    // ═══════════════════════════════ Constructors ═══════════════════════════════
    public KarateExecutor() { this(ExecutorConfig.defaultConfig()); }
    public KarateExecutor(ExecutorConfig config) { this.config = config; }

    // ═══════════════════════════════ Main execution ═══════════════════════════════
    public ExecutionResult validateSyntax(String content)              { return validateSyntax(content, "test"); }
    public ExecutionResult validateSyntax(String content, String name) { return executeTest(content, name, config.getTestMode()); }
    /** 這次執行的總時間上限；列數不同，需要的時間也不同。 */
    public void setExecuteTimeoutSeconds(int seconds) {
        config.executeTimeoutSeconds(seconds);
    }


    public ExecutionResult executeTest(String karateContent, String testName, TestMode testMode) {
        final TestMode mode = (testMode == null) ? config.getTestMode() : testMode;
        Path tempDir = null;
        ExecutionResult result = null;
        long startTime = System.currentTimeMillis();
        try {
            tempDir = createTempDirectory(testName);
            final RunState state = new RunState(config, mode);
            String content = (mode == TestMode.EXECUTE) ? injectHttpTimeouts(karateContent, state) : karateContent;
            final Path featureFile = writeKarateFile(tempDir, content, testName);
            final Path reportDir = tempDir.resolve("reports");

            int waitSeconds = (mode == TestMode.EXECUTE)
                    // 協作式中止需要讓進行中的請求結束，Karate 初始化也要時間，所以多給「讀取逾時 + 20 秒」的寬限
                    ? config.getExecuteTimeoutSeconds() + config.getReadTimeoutMs() / 1000 + 20
                    : config.getTimeoutSeconds();

            result = runInThread(() -> executeFeature(featureFile, reportDir, state), waitSeconds, state);

            long elapsed = System.currentTimeMillis() - startTime;
            return ExecutionResult.Builder.from(result)
                    .executionTime(elapsed)
                    .tempDirectoryPath(tempDir.toString())
                    .build();

        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - startTime;
            result = new ExecutionResult.Builder()
                    .syntaxValid(false).executionSuccessful(false)
                    .errorOutput("Exception: " + e.getMessage())
                    .exitCode(-1).executionTime(elapsed)
                    .addSyntaxError("System error: " + e.getMessage())
                    .tempDirectoryPath(tempDir != null ? tempDir.toString() : "")
                    .usedExecutionMode(ExecutionMode.AUTO_DETECT).usedTestMode(mode)
                    .build();
            return result;
        } finally {
            // Future.cancel(true) 無法保證 Karate / Netty 立刻停止。逾時時保留工作目錄，
            // 避免背景 Runner 還在讀 feature 或寫 report 時檔案被刪除，也方便除錯。
            // 正常完成仍照原設定清理。
            if (config.isCleanupTempFiles() && tempDir != null
                    && result != null && !result.isTimedOut()) cleanupTempDirectory(tempDir);
        }
    }

    // 在獨立 daemon 執行緒執行，避免佔用 Tomcat 請求執行緒造成 deadlock
    private ExecutionResult runInThread(Callable<ExecutionResult> task, int waitSeconds, RunState state) {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();

        ExecutorService executor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "karate-runner-" + System.currentTimeMillis());
            t.setDaemon(true);
            t.setContextClassLoader(cl);
            return t;
        });

        long start = System.currentTimeMillis();
        Future<ExecutionResult> future = executor.submit(task);

        try {
            // 先檢查 Runner 是否真的開始執行。過去沒有這一層時，Runner 初始化卡住會讓
            // Web 請求每次無條件空等 220 秒，且完全沒有逐列 HTTP 記錄可供修復流程使用。
            int startupWait = Math.min(RUNNER_STARTUP_TIMEOUT_SECONDS, waitSeconds);
            try {
                return future.get(startupWait, TimeUnit.SECONDS);
            } catch (TimeoutException startupTimeout) {
                if (!state.hasStarted()) {
                    state.abort = true;
                    future.cancel(true);
                    long elapsed = System.currentTimeMillis() - start;
                    System.out.println("   Karate Runner startup timeout (" + startupWait + "s)");
                    return buildStartupTimeoutResult(state, elapsed);
                }
            }

            long elapsedSeconds = TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis() - start);
            long remainingSeconds = Math.max(1, waitSeconds - elapsedSeconds);
            return future.get(remainingSeconds, TimeUnit.SECONDS);

        } catch (TimeoutException e) {
            state.abort = true;               // 通知 hook：尚未開始的 Scenario 不再送出
            future.cancel(true);
            long elapsed = System.currentTimeMillis() - start;
            System.out.println("   Karate timeout (" + waitSeconds + "s)");
            if (state.mode == TestMode.EXECUTE) {
                // 保留已經跑完的部分結果
                return buildExecuteResult(state, true, elapsed);
            }
            return new ExecutionResult.Builder()
                    .syntaxValid(false).executionSuccessful(false)
                    .timedOut(true).partialExecution(false)
                    .exitCode(-2).executionTime(elapsed)
                    .errorOutput("Timeout: exceeded " + waitSeconds + "s")
                    .addSyntaxError("timeout")
                    .usedExecutionMode(ExecutionMode.RUNNER_API).usedTestMode(state.mode)
                    .build();

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            long elapsed = System.currentTimeMillis() - start;
            return new ExecutionResult.Builder()
                    .syntaxValid(false).executionSuccessful(false)
                    .errorOutput("Interrupted").exitCode(-3).executionTime(elapsed)
                    .addSyntaxError("Interrupted")
                    .usedExecutionMode(ExecutionMode.RUNNER_API).usedTestMode(state.mode)
                    .build();

        } catch (ExecutionException e) {
            // feature 解析失敗（例如 Examples 欄位數不符）會走到這裡
            long elapsed = System.currentTimeMillis() - start;
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            System.err.println("   Runner exception: " + cause.getMessage());
            return new ExecutionResult.Builder()
                    .syntaxValid(false).executionSuccessful(false)
                    .errorOutput("Runner exception: " + cause.getMessage())
                    .exitCode(-1).executionTime(elapsed)
                    .addSyntaxError("Runner exception: " + cause.getMessage())
                    .usedExecutionMode(ExecutionMode.RUNNER_API).usedTestMode(state.mode)
                    .build();
        } finally {
            executor.shutdownNow();
        }
    }

    private ExecutionResult buildStartupTimeoutResult(RunState state, long elapsed) {
        return new ExecutionResult.Builder()
                .syntaxValid(true).executionSuccessful(false)
                .timedOut(true).partialExecution(false)
                .exitCode(-2).executionTime(elapsed)
                .errorOutput("Runner startup timeout: beforeScenario was not reached within "
                        + RUNNER_STARTUP_TIMEOUT_SECONDS + "s")
                .addWarning("Karate Runner did not start; no HTTP request was sent")
                .usedExecutionMode(ExecutionMode.RUNNER_API).usedTestMode(state.mode)
                .build();
    }

    // ═══════════════════════════════ 執行一份 feature ═══════════════════════════════
    private ExecutionResult executeFeature(Path featureFile, Path reportDir, RunState state) throws Exception {
        final boolean execute = state.mode == TestMode.EXECUTE;
        System.out.println(execute
                ? "  Karate run (sending real HTTP requests)..."
                : "  Karate syntax check...");
        long start = System.currentTimeMillis();

        LogRouter.mute();       // Karate 自己印的內容不顯示，由下面整理過的摘要取代
        Results results;
        try {
            results = Runner.builder()
                .path(featureFile.toString())
                .configDir(featureFile.getParent().toString())   // 不去讀 classpath 上別人的 karate-config.js
                .reportDir(reportDir.toString())
                .hook(state)
                .outputHtmlReport(execute)
                .outputCucumberJson(false)
                .outputJunitXml(false)
                .backupReportDir(false)
                .dryRun(!execute)
                .parallel(1);
        } finally {
            LogRouter.unmute();
        }

        long elapsed = System.currentTimeMillis() - start;

        if (execute) {
            ExecutionResult r = buildExecuteResult(state, false, elapsed);
            System.out.printf("  Run done: %d scenarios (%dms)%n", r.getScenariosTotal(), elapsed);
            return r;
        }

        // ── 只檢查語法 ──
        int failed = results.getFailCount();
        int total  = calculateTotalScenarios(results);
        System.out.printf("  Syntax check done: %d scenarios (%dms)%n", total, elapsed);

        ExecutionResult.Builder b = new ExecutionResult.Builder()
                .syntaxValid(failed == 0)
                .executionSuccessful(failed == 0)
                .exitCode(failed > 0 ? 1 : 0)
                .executionTime(elapsed)
                .scenariosTotal(total)
                .scenariosPassed(total - failed)
                .scenariosFailed(failed)
                .usedExecutionMode(ExecutionMode.RUNNER_API)
                .usedTestMode(TestMode.DRY_RUN);

        if (failed > 0) {
            extractScenarioErrors(results).forEach(err -> b.addSyntaxError(err.getErrorMessage()));
        }
        return b.build();
    }

    /** 把 hook 收集到的逐列紀錄轉成 ExecutionResult。 */
    private ExecutionResult buildExecuteResult(RunState state, boolean timedOut, long elapsed) {
        List<ScenarioRecord> recs = state.snapshot();
        int passed = 0, failed = 0, skipped = 0;
        boolean scriptDefect = false;
        StringBuilder log = new StringBuilder();
        StringBuilder syntaxText = new StringBuilder();

        ExecutionResult.Builder b = new ExecutionResult.Builder()
                .executionTime(elapsed)
                .usedExecutionMode(ExecutionMode.RUNNER_API)
                .usedTestMode(TestMode.EXECUTE)
                .scenarioRecords(recs);

        for (ScenarioRecord r : recs) {
            String label = "[L" + r.line + "] " + r.name + (r.outlineExample ? " " + r.exampleData : "");
            if (r.skipped) {
                skipped++;
                log.append(label).append(" | SKIPPED (").append(r.errorType).append(")\n");
                continue;
            }
            if (r.passed) passed++; else failed++;

            for (HttpCallRecord c : r.getCalls()) {
                log.append(label).append(" | ").append(c.method).append(' ').append(c.url)
                        .append(" -> ").append(c.status).append(" (").append(c.responseTimeMillis).append("ms)");
                if (c.requestBody != null) log.append(" | request: ").append(c.requestBody);
                log.append(" | response: ")
                        .append(c.binary ? "(binary " + c.responseBytes + " bytes)" : (c.responseBody == null ? "" : c.responseBody))
                        .append('\n');
            }
            if (!r.passed) {
                if (r.getCalls().isEmpty()) {
                    log.append(label).append(" | (no HTTP response) ").append(r.errorType).append('\n');
                }
                Integer actual = r.getActualStatus();
                ScenarioError se = new ScenarioError(
                        r.name, r.line, r.errorType, r.errorMessage,
                        actual == null ? null : String.valueOf(actual),
                        r.assertedStatusCodes.isEmpty() ? null : r.assertedStatusCodes.toString(),
                        r.failedStep);
                b.addScenarioError(se);
                b.addExecutionFailure(se.toString());
                if ("SCRIPT_ERROR".equals(r.errorType)) {
                    scriptDefect = true;
                    b.addSyntaxError(r.errorMessage);
                    syntaxText.append(r.errorMessage).append('\n');
                }
            }
        }
        if (skipped > 0) {
            b.addWarning(skipped + " scenario(s) were not sent (method not allowed, or time limit reached)");
        }

        // 因為總時間用完而沒送出的 Scenario，也要讓結果標示為逾時／部分執行，不能顯示成全部通過
        for (ScenarioRecord r : recs) {
            if ("SKIPPED_TIME".equals(r.errorType)) { timedOut = true; break; }
        }
        // 每個請求的結果直接印到主控台（狀態碼、耗時、錯誤分類），不用另外寫程式去看
        for (ScenarioRecord r : LogRouter.VERBOSE ? recs : List.<ScenarioRecord>of()) {
            List<HttpCallRecord> cs = r.getCalls();
            HttpCallRecord last = cs.isEmpty() ? null : cs.get(cs.size() - 1);
            System.out.println("    [L" + r.line + "] " + (r.skipped ? "SKIP" : (r.passed ? "PASS" : "FAIL"))
                    + " " + (r.declaredMethod == null ? "?" : r.declaredMethod)
                    + (last == null ? "" : " " + last.getUrl() + " -> " + last.getStatus()
                    + " (" + last.getResponseTimeMillis() + "ms)")
                    + (r.passed ? "" : "  [" + r.errorType + "]"));
        }
        boolean ok = failed == 0 && !timedOut;
        return b.syntaxValid(!scriptDefect)
                .executionSuccessful(ok)
                .timedOut(timedOut)
                .partialExecution(timedOut)
                .exitCode(ok ? 0 : 1)
                .scenariosTotal(recs.size())
                .scenariosPassed(passed)
                .scenariosFailed(failed)
                .standardOutput(log.toString())
                .errorOutput(syntaxText.toString())
                .build();
    }

    // ═══════════════════════════════ Hook：逐列擷取 ═══════════════════════════════
    private static final Pattern METHOD_STEP =
            Pattern.compile("^\\s*method\\s+(\\w+)\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern STATUS_ASSERT =
            Pattern.compile("match\\s*\\[([^\\]]*)\\]\\s*contains\\s*responseStatus", Pattern.CASE_INSENSITIVE);
    private static final Pattern STATUS_STEP =
            Pattern.compile("^\\s*status\\s+(\\d{3})\\s*$", Pattern.CASE_INSENSITIVE);

    private static class RunState implements RuntimeHook {
        final ExecutorConfig cfg;
        final TestMode mode;
        volatile long deadlineNanos = Long.MAX_VALUE;
        volatile boolean abort;
        volatile boolean started;
        volatile int lineOffset;
        final List<ScenarioRecord> records = Collections.synchronizedList(new ArrayList<>());
        final Map<ScenarioRuntime, ScenarioRecord> live =
                Collections.synchronizedMap(new IdentityHashMap<>());
        private long lastCallNanos = 0;

        RunState(ExecutorConfig cfg, TestMode mode) {
            this.cfg = cfg;
            this.mode = mode;
        }

        List<ScenarioRecord> snapshot() {
            synchronized (records) {
                for (ScenarioRecord r : records) {
                    if (!r.finished && !r.skipped) {          // 時間到時還在跑的那一筆
                        r.finished = true;
                        r.passed = false;
                        r.errorType = "TIMEOUT";
                        r.errorMessage = "aborted: time limit reached while this scenario was running";
                    }
                }
                return new ArrayList<>(records);
            }
        }

        boolean hasStarted() {
            return started;
        }

        @Override
        public boolean beforeScenario(ScenarioRuntime sr) {
            started = true;
            // 總時間從「第一個 Scenario 真正開始」才起算，不含 Karate 自己的初始化時間
            if (deadlineNanos == Long.MAX_VALUE) {
                deadlineNanos = System.nanoTime()
                        + TimeUnit.SECONDS.toNanos(Math.max(1, cfg.getExecuteTimeoutSeconds()));
            }
            Scenario sc = sr.scenario;
            ScenarioRecord rec = new ScenarioRecord();
            rec.name = sc.getName();
            rec.line = Math.max(1, sc.getLine() - lineOffset);
            rec.outlineExample = sc.isOutlineExample();
            rec.exampleIndex = sc.getExampleIndex();
            if (sc.getExampleData() != null) rec.exampleData.putAll(sc.getExampleData());
            for (Step st : sc.getSteps()) {
                String t = st.getText();
                if (t == null) continue;
                Matcher m = METHOD_STEP.matcher(t);
                if (m.find()) rec.declaredMethod = m.group(1).toUpperCase(Locale.ROOT);
                Matcher a = STATUS_ASSERT.matcher(t);
                if (a.find()) rec.assertedStatusCodes = parseCodes(a.group(1));
                Matcher s = STATUS_STEP.matcher(t);
                if (s.find()) rec.assertedStatusCodes = parseCodes(s.group(1));
            }
            records.add(rec);

            if (abort || System.nanoTime() > deadlineNanos) {
                markSkipped(rec, "SKIPPED_TIME", "time limit reached before this scenario started");
                return false;
            }
            if (rec.declaredMethod != null && !cfg.getAllowedMethods().contains(rec.declaredMethod)) {
                markSkipped(rec, "SKIPPED_METHOD", "method " + rec.declaredMethod + " is not in allowedMethods");
                return false;
            }
            live.put(sr, rec);
            return true;
        }

        private void markSkipped(ScenarioRecord rec, String type, String msg) {
            rec.skipped = true;
            rec.finished = true;
            rec.passed = false;
            rec.errorType = type;
            rec.errorMessage = msg;
        }

        @Override
        public void beforeHttpCall(HttpRequest request, ScenarioRuntime sr) {
            if (abort || System.nanoTime() > deadlineNanos) {
                abort = true;
                throw new CancellationException("Karate execution time limit reached before HTTP request");
            }
            long delay = cfg.getRequestDelayMs();
            if (delay <= 0) return;
            if (lastCallNanos != 0) {
                long waitMs = delay - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastCallNanos);
                if (waitMs > 0) {
                    try { Thread.sleep(waitMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
            }
            lastCallNanos = System.nanoTime();
        }

        @Override
        public void afterHttpCall(HttpRequest req, Response resp, ScenarioRuntime sr) {
            ScenarioRecord rec = live.get(sr);
            if (rec == null) return;
            try {
                int max = cfg.getMaxBodyChars();
                byte[] rb = req.getBody();
                String reqBody = (rb != null && rb.length > 0) ? cut(new String(rb, StandardCharsets.UTF_8), max) : null;
                int status = resp == null ? 0 : resp.getStatus();
                long ms = resp == null ? 0 : resp.getResponseTime();
                boolean bin = resp != null && resp.isBinary();
                byte[] body = resp == null ? null : resp.getBody();
                String text = (!bin && body != null) ? cut(new String(body, StandardCharsets.UTF_8), max) : null;
                rec.calls.add(new HttpCallRecord(req.getMethod(), req.getUrl(), reqBody, status, ms,
                        bin, body == null ? 0 : body.length, text));
            } catch (Exception ignore) {
                // 擷取失敗不能影響測試本身
            }
        }

        @Override
        public void afterScenario(ScenarioRuntime sr) {
            ScenarioRecord rec = live.remove(sr);
            if (rec == null) return;
            ScenarioResult r = sr.result;
            rec.durationMillis = (long) r.getDurationMillis();
            rec.passed = !r.isFailed();
            if (!rec.passed) {
                StepResult fs = r.getFailedStep();
                if (fs != null && fs.getStep() != null) rec.failedStep = fs.getStep().getText();
                String msg = r.getErrorMessage();
                rec.errorMessage = cut(msg, 800);
                rec.errorType = classify(msg);
            }
            rec.finished = true;
        }
    }

    /** 錯誤分類：TIMEOUT / SCRIPT_ERROR / ASSERTION / HTTP（連線類）/ OTHER */
    static String classify(String msg) {
        if (msg == null) return "OTHER";
        String m = msg.toLowerCase(Locale.ROOT);
        // 斷言要最先判斷：訊息裡帶著 response，內容剛好有 timeout、connect 這些字時不能誤判成環境問題
        if (m.contains("match failed") || m.contains("status code was") || m.contains("assertion")) return "ASSERTION";
        if (m.contains("is not defined") || m.contains("referenceerror") || m.contains("syntaxerror")
                || m.contains("js failed") || m.contains("evaluation failed")) return "SCRIPT_ERROR";
        if (m.contains("timed out") || m.contains("timeout")) return "TIMEOUT";
        if (m.contains("connection refused") || m.contains("unknownhost") || m.contains("unknown host")
                || m.contains("no route to host") || m.contains("connect") || m.contains("ssl")
                || m.contains("handshake") || m.contains("network")) return "HTTP";
        return "OTHER";
    }

    static List<Integer> parseCodes(String csv) {
        List<Integer> out = new ArrayList<>();
        for (String s : csv.split(",")) {
            String t = s.trim();
            if (t.matches("\\d{3}")) out.add(Integer.parseInt(t));
        }
        return out;
    }

    private static String cut(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max) + "...(truncated)";
    }

    /** 在 Background 注入連線與讀取逾時；回傳新內容，並把新增的行數記到 state 以便換算行號。 */
    private String injectHttpTimeouts(String content, RunState state) {
        String norm = (content == null ? "" : content).replace("\r\n", "\n");
        String[] lines = norm.split("\n", -1);
        String c1 = "    * configure connectTimeout = " + config.getConnectTimeoutMs();
        String c2 = "    * configure readTimeout = " + config.getReadTimeoutMs();
        List<String> out = new ArrayList<>();
        boolean injected = false;
        for (String l : lines) {
            out.add(l);
            if (!injected && l.trim().equals("Background:")) {
                out.add(c1);
                out.add(c2);
                injected = true;
                state.lineOffset = 2;
            }
        }
        if (!injected) {
            // 插在第一個 Scenario 前面，不能緊貼 Feature 那一行：Feature 底下可能有多行說明文字
            List<String> out2 = new ArrayList<>();
            boolean done = false;
            for (String l : lines) {
                String t = l.trim();
                if (!done && (t.startsWith("Scenario") || t.startsWith("@"))) {
                    out2.add("  Background:");
                    out2.add(c1);
                    out2.add(c2);
                    done = true;
                    state.lineOffset = 3;
                }
                out2.add(l);
            }
            out = out2;
        }
        return String.join("\n", out);
    }

    // ═══════════════════════════ Karate 1.4.1 compatible APIs ═══════════════════════════
    private int calculateTotalScenarios(Results results) {
        AtomicInteger total = new AtomicInteger(0);
        results.getFeatureResults().forEach(fr -> total.addAndGet(fr.getScenarioResults().size()));
        return total.get();
    }

    private List<ScenarioError> extractScenarioErrors(Results results) {
        List<ScenarioError> errors = new ArrayList<>();
        List<FeatureResult> featureResults = results.getFeatureResults().collect(Collectors.toList());

        for (FeatureResult featureResult : featureResults) {
            for (ScenarioResult scenarioResult : featureResult.getScenarioResults()) {
                boolean hasFailed = scenarioResult.getStepResults().stream()
                        .anyMatch(sr -> sr.getResult() != null && sr.getResult().isFailed());
                if (!hasFailed) continue;

                String scenarioName = scenarioResult.getScenario().getName();
                int    scenarioLine = scenarioResult.getScenario().getLine();
                String errorMessage   = "Unknown error";
                String actualStatus   = null;
                String expectedStatus = null;
                String errorType      = "ASSERTION";
                String stepText       = null;

                for (StepResult sr : scenarioResult.getStepResults()) {
                    if (sr.getResult() == null || !sr.getResult().isFailed()) continue;
                    Throwable err = sr.getResult().getError();
                    if (err != null) {
                        errorMessage   = err.getMessage() != null ? err.getMessage() : err.toString();
                        actualStatus   = extractStatusCode(errorMessage, "status code was:", "actual:");
                        expectedStatus = extractStatusCode(errorMessage, "expected:");
                        if (errorMessage.toLowerCase().contains("timeout") ||
                                errorMessage.toLowerCase().contains("timed out")) {
                            errorType = "TIMEOUT";
                        } else if (errorMessage.toLowerCase().contains("connection") ||
                                errorMessage.toLowerCase().contains("network")) {
                            errorType = "HTTP";
                        }
                    }
                    Step step = sr.getStep();
                    if (step != null) stepText = step.getText();
                    break;
                }
                errors.add(new ScenarioError(scenarioName, scenarioLine, errorType,
                        errorMessage, actualStatus, expectedStatus, stepText));
            }
        }
        return errors;
    }

    private String extractStatusCode(String errorMessage, String... patterns) {
        if (errorMessage == null) return null;
        for (String pattern : patterns) {
            int idx = errorMessage.indexOf(pattern);
            if (idx < 0) continue;
            Matcher m = Pattern.compile("(\\d+)").matcher(
                    errorMessage.substring(idx + pattern.length()).trim());
            if (m.find()) return m.group(1);
        }
        return null;
    }

    // ═══════════════════════════════ 其他公開方法（維持原樣） ═══════════════════════════════
    public static int countActualTestRuns(String featureContent) {
        if (featureContent == null || featureContent.trim().isEmpty()) return 0;
        int count = 0;
        boolean inOutline = false, inExamples = false, headerParsed = false;
        for (String line : featureContent.split("\n")) {
            String t = line.trim();
            if      (t.startsWith("Scenario Outline:")) { inOutline=true; inExamples=false; headerParsed=false; continue; }
            else if (t.startsWith("Scenario:"))          { inOutline=false; inExamples=false; count++; continue; }
            if (inOutline && t.startsWith("Examples:"))  { inExamples=true; headerParsed=false; continue; }
            if (inExamples && t.startsWith("|"))         { if (!headerParsed) headerParsed=true; else count++; continue; }
            if (inExamples && !t.isEmpty() && !t.startsWith("|") && !t.startsWith("#")) {
                inExamples=false; inOutline=false;
            }
        }
        return count;
    }

    public List<ExecutionResult> validateMultipleSyntax(List<String> contents) {
        List<ExecutionResult> results = new ArrayList<>();
        for (int i = 0; i < contents.size(); i++)
            results.add(validateSyntax(contents.get(i), "batch_" + (i + 1)));
        return results;
    }

    public boolean isKarateAvailable() {
        try { Class.forName("com.intuit.karate.Runner"); return true; }
        catch (ClassNotFoundException e) { return false; }
    }

    public String getEnvironmentInfo() {
        String maxStr = config.getMaxScenariosForExecution() == Integer.MAX_VALUE
                ? "unlimited"
                : String.valueOf(config.getMaxScenariosForExecution());
        return "KarateExecutor v7.0 | Runner API: " + (isKarateAvailable() ? "available" : "unavailable") +
                " | timeout:" + config.getTimeoutSeconds() + "s" +
                " | executeTimeout:" + config.getExecuteTimeoutSeconds() + "s" +
                " | maxScenarios:" + maxStr +
                " | mode:" + config.getTestMode();
    }

    private Path createTempDirectory(String testName) throws IOException {
        String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS"));
        return Files.createTempDirectory(TEMP_DIR_PREFIX + testName + "_" + ts);
    }

    private Path writeKarateFile(Path tempDir, String content, String testName) throws IOException {
        Path f = tempDir.resolve(testName + ".feature");
        Files.write(f, content.getBytes("UTF-8"));
        return f;
    }

    private void cleanupTempDirectory(Path tempDir) {
        try {
            Files.walk(tempDir)
                    .sorted(Comparator.reverseOrder())
                    .map(Path::toFile)
                    .forEach(File::delete);
        } catch (IOException ignored) {}
    }
}
