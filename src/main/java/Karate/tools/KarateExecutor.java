package Karate.tools;

import com.intuit.karate.Results;
import com.intuit.karate.Runner;
import com.intuit.karate.core.ScenarioResult;
import com.intuit.karate.core.FeatureResult;
import com.intuit.karate.core.Step;
import com.intuit.karate.core.StepResult;

import java.io.*;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.intuit.karate.RuntimeHook;
import com.intuit.karate.core.ScenarioRuntime;
import com.intuit.karate.http.HttpRequest;
import com.intuit.karate.http.Response;

/**
 * Karate測試執行器 v5.4
 *
 * v5.4 修正：
 * ✅ Fix1：HTTP timeout 設定改為注入 feature 檔案內的 Background * configure 步驟。
 *          原 v5.3 把 karate-config.js 寫到 temp 目錄的 parent，
 *          但 Karate Runner 只從 classpath root（src/test/resources/）讀取此檔，
 *          temp 目錄不在 classpath，HTTP timeout 完全沒有生效。
 *          修正後在 feature 的 Background 中直接加入：
 *            * configure connectTimeout = 10000
 *            * configure readTimeout = 15000
 *          這兩行跟隨 feature 檔案走，無論 classpath 如何都一定生效。
 *
 * v5.3 原有修正（保留）：
 * 1. 最大超時改為 300 秒（5 分鐘）
 * 2. parallel(1) -> parallel(4) 加速並行執行
 * 3. newSingleThreadExecutor -> newCachedThreadPool 防止 deadlock
 * 4. DEFAULT_MAX_SCENARIOS_FOR_EXECUTION 改為 Integer.MAX_VALUE
 */
public class KarateExecutor {

    private static final String TEMP_DIR_PREFIX = "karate_test_";
    private static final int DEFAULT_TIMEOUT_SECONDS = 30;
    private static final int DEFAULT_MAX_SCENARIOS_FOR_EXECUTION = Integer.MAX_VALUE; // v5.3
    private final ExecutorConfig config;

    public enum TestMode { DRY_RUN }
    public enum ExecutionMode { AUTO_DETECT, CLASSPATH, RUNNER_API }

    // Config
    public static class ExecutorConfig {
        private String karateJarPath = "";
        private int timeoutSeconds = DEFAULT_TIMEOUT_SECONDS;
        private boolean cleanupTempFiles = true;
        private boolean verboseOutput = false;
        private String javaCommand = "java";
        private List<String> additionalJvmArgs = new ArrayList<>();
        private ExecutionMode executionMode = ExecutionMode.AUTO_DETECT;
        private TestMode testMode = TestMode.DRY_RUN;
        private int maxScenariosForExecution = DEFAULT_MAX_SCENARIOS_FOR_EXECUTION;
        private String reportDir = "target/karate-reports";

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

        public static ExecutorConfig defaultConfig() { return new ExecutorConfig(); }

        /** 快速語法檢查（60 秒 timeout，DRY_RUN） */
        public static ExecutorConfig quickCheck() {
            return new ExecutorConfig().timeoutSeconds(60).testMode(TestMode.DRY_RUN);
        }

        /** 標準語法檢查（30 秒 timeout，DRY_RUN） */
        public static ExecutorConfig standardCheck() {
            return new ExecutorConfig().timeoutSeconds(30).testMode(TestMode.DRY_RUN);
        }

        /**
         * 向下相容：原 fullTest() 已改為 DRY_RUN。
         * 真實 HTTP 執行請改用 KarateSubprocessExecutor。
         */
        public static ExecutorConfig fullTest() {
            return standardCheck();
        }

        /**
         * 向下相容：原 comprehensive() 已改為 DRY_RUN。
         */
        public static ExecutorConfig comprehensive() {
            return standardCheck();
        }
    }

    // ScenarioError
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

    // ExecutionResult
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
        }

        public boolean isSyntaxValid()             { return syntaxValid; }
        public boolean isExecutionSuccessful()     { return executionSuccessful; }
        public boolean isTimedOut()                { return timedOut; }
        public boolean isPartialExecution()        { return partialExecution; }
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
            TestMode       usedTestMode      = TestMode.DRY_RUN;
            ExecutionResult dryRunResult     = null;
            int scenariosPassed=0, scenariosFailed=0, scenariosTotal=0;
            List<ScenarioError> scenarioErrors = new ArrayList<>();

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
            public ExecutionResult build()                   { return new ExecutionResult(this); }
        }
    }

    // Constructors
    public KarateExecutor() { this(ExecutorConfig.defaultConfig()); }
    public KarateExecutor(ExecutorConfig config) { this.config = config; }

    // Main execution
    public ExecutionResult validateSyntax(String content)              { return validateSyntax(content, "test"); }
    public ExecutionResult validateSyntax(String content, String name) { return executeTest(content, name, config.getTestMode()); }

    public ExecutionResult executeTest(String karateContent, String testName, TestMode testMode) {
        Path tempDir = null;
        long startTime = System.currentTimeMillis();
        try {
            tempDir = createTempDirectory(testName);
            final Path featureFile = writeKarateFile(tempDir, karateContent, testName);

            // v6.0：只支援 DRY_RUN，不發送任何 HTTP 請求
            ExecutionResult result = runInThread(() -> executeDryRun(featureFile));

            long elapsed = System.currentTimeMillis() - startTime;
            ExecutionResult.Builder builder = new ExecutionResult.Builder()
                    .syntaxValid(result.isSyntaxValid())
                    .executionSuccessful(result.isExecutionSuccessful())
                    .standardOutput(result.getStandardOutput())
                    .errorOutput(result.getErrorOutput())
                    .exitCode(result.getExitCode())
                    .executionTime(elapsed)
                    .tempDirectoryPath(tempDir.toString())
                    .usedExecutionMode(ExecutionMode.RUNNER_API)
                    .usedTestMode(TestMode.DRY_RUN)
                    .scenariosPassed(result.getScenariosPassed())
                    .scenariosFailed(result.getScenariosFailed())
                    .scenariosTotal(result.getScenariosTotal())
                    .timedOut(result.isTimedOut())
                    .partialExecution(false);
            result.getSyntaxErrors().forEach(builder::addSyntaxError);
            return builder.build();

        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - startTime;
            return new ExecutionResult.Builder()
                    .syntaxValid(false).executionSuccessful(false)
                    .errorOutput("Exception: " + e.getMessage())
                    .exitCode(-1).executionTime(elapsed)
                    .addSyntaxError("System error: " + e.getMessage())
                    .tempDirectoryPath(tempDir != null ? tempDir.toString() : "")
                    .usedExecutionMode(ExecutionMode.AUTO_DETECT).usedTestMode(TestMode.DRY_RUN)
                    .build();
        } finally {
            if (config.isCleanupTempFiles() && tempDir != null) cleanupTempDirectory(tempDir);
        }
    }

    // DRY_RUN 專用：runInThread 防止 Tomcat thread pool deadlock
    // FULL_EXECUTION 已改為直接在當前 thread 執行（v5.6）
    private ExecutionResult runInThread(Callable<ExecutionResult> task) {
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
            return future.get(config.getTimeoutSeconds(), TimeUnit.SECONDS);

        } catch (TimeoutException e) {
            future.cancel(true);
            long elapsed = System.currentTimeMillis() - start;
            System.out.println("   DRY_RUN Timeout (" + config.getTimeoutSeconds() + "s)");
            return new ExecutionResult.Builder()
                    .syntaxValid(false).executionSuccessful(false)
                    .timedOut(true).partialExecution(false)
                    .exitCode(-2).executionTime(elapsed)
                    .errorOutput("DRY_RUN Timeout: exceeded " + config.getTimeoutSeconds() + "s")
                    .addSyntaxError("DRY_RUN timeout")
                    .build();

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            long elapsed = System.currentTimeMillis() - start;
            return new ExecutionResult.Builder()
                    .syntaxValid(false).executionSuccessful(false)
                    .errorOutput("Interrupted").exitCode(-3).executionTime(elapsed)
                    .addSyntaxError("Interrupted").build();

        } catch (ExecutionException e) {
            long elapsed = System.currentTimeMillis() - start;
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            System.err.println("   Runner exception: " + cause.getMessage());
            return new ExecutionResult.Builder()
                    .syntaxValid(false).executionSuccessful(false)
                    .errorOutput("Runner exception: " + cause.getMessage())
                    .exitCode(-1).executionTime(elapsed)
                    .addSyntaxError("Runner exception: " + cause.getMessage()).build();
        } finally {
            executor.shutdownNow();
        }
    }


    private ExecutionResult executeDryRun(Path featureFile) throws Exception {
        System.out.println("  DRY_RUN syntax check...");
        long start = System.currentTimeMillis();

        Results results = Runner.path(featureFile.toString())
                .dryRun(true)
                .parallel(1);

        long elapsed = System.currentTimeMillis() - start;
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

    // Karate 1.4.1 compatible APIs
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
        return "KarateExecutor v5.4 | Runner API: " + (isKarateAvailable() ? "available" : "unavailable") +
                " | timeout:" + config.getTimeoutSeconds() + "s" +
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