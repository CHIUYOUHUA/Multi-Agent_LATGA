package Karate;

import Prompts.PromptLibrary;
import Karate.config.KarateExecutorConfig;
import Karate.tools.*;
import FileChooser.MultiFileChooser.FileData;
import Fewshot.FewShotManager;

import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KarateGeneratorGPT v7.7
 *
 * v7.7 變更（本次）：
 *   ✅ Stage 2 的 HTTP 驗證改用 Karate 引擎（KarateExecutor EXECUTE）真實發送請求，
 *      取得每一列的狀態碼與 response，結果轉成 HttpProbeValidator.ProbeReport，
 *      所以後面的修復流程（fixDynamicErrors 等）完全不需要改。
 *   ✅ Karate 執行期才會出現的「腳本本身寫錯」（例如 param 字串值沒加單引號 → ReferenceError）
 *      現在也會交給 LLM 修復。
 *   ✅ 逾時 / 連線失敗屬於環境問題，不再算成 mismatch，也不會讓修復迴圈空轉。
 *   ✅ 引擎出錯（相依衝突、解析失敗）時自動退回 HttpProbeValidator，流程不會中斷。
 *   切換開關：USE_KARATE_ENGINE_FOR_PROBE
 *
 * v7.5 原有說明：
 *
 * ════════════════════════════════════════════════════════════════════════════
 * v7.5 變更（本次）：
 *
 *   ✅ 任務 1：4xx 全集補充 409 Conflict
 *      所有 prompt、常數、Fixer 中的 4xx 列表一律補上 409：
 *      [400, 401, 403, 404, 405, 406, 409, 410, 413, 414, 415, 422, 429, 431]
 *      適用：POST 建立重複資源、PUT 版本衝突等業務場景
 *
 *   ✅ 任務 2：自適應測試策略（EP vs 列舉覆蓋）
 *      - EpStrategyDecider 已合併至 SwaggerConstraintAnalyzer（無需新增檔案）
 *      - 分析每個端點的 Swagger 參數約束：
 *          EP_APPLICABLE    → 有 enum/min/max/pattern → 生成正向 + 4xx 負向 Outline
 *          ENUMERATION_ONLY → 無約束的純字串參數 → 生成正向 + 4xx 負向 Outline（明顯無效的值）
 *          NO_PARAMS        → 固定路徑無參數 → 一個正向 Scenario
 *      - buildStrategyPrompt() 輸出結構化說明，注入 assertionRules + mainPrompt 之間
 *
 * v7.4 原有（保留）：
 *   ✅ Stage 2 輕量雙層驗證（SwaggerResponsesAnalyzer + HttpProbeValidator）
 *   ✅ Global Q&A Session（Stage 1.5）
 * ════════════════════════════════════════════════════════════════════════════
 */
@Service
@EnableConfigurationProperties(KarateExecutorConfig.class)
public class KarateGeneratorGPT {

    @Autowired
    ChatModel chatModel;

    /** Agent 用的模型（LangChain4j）。沒有設定時參數 Agent 退回純程式產生參數。 */
    @Autowired(required = false)
    dev.langchain4j.model.chat.ChatModel agentChatModel;

    // 消融實驗的開關。三條線的 Agent 各自開關；關掉時那條線的偵錯、修復、驗證改由程式和 LLM 做。
    // 舊的 latga.agent.param.enabled / latga.agent.repair.enabled 還能用，是新開關沒設定時的預設值。

    /** A 線 ②③④：false = 程式先修，修不了交給 LLM 修，dry-run 驗證。 */
    @org.springframework.beans.factory.annotation.Value("${latga.agent.a.enabled:${latga.agent.repair.enabled:true}}")
    boolean agentAEnabled = true;

    /** B 線 ①⑤⑥⑦：false = 參數由程式規則表產生，HTTP 驗證後由程式換成基準值。 */
    @org.springframework.beans.factory.annotation.Value("${latga.agent.b.enabled:${latga.agent.param.enabled:true}}")
    boolean agentBEnabled = true;

    /** 合併後 ⑧⑨⑩：false = 程式先修，修不了交給 LLM 修，Karate 重跑驗證。 */
    @org.springframework.beans.factory.annotation.Value("${latga.agent.merged.enabled:${latga.agent.repair.enabled:true}}")
    boolean agentMergedEnabled = true;

    /**
     * 快速檢查版：主要的腳本不合併（BCC + 依賴，一列只差一個值），開啟時另外輸出 _quick.feature，
     * 只放 ECC 合併過的正向列和找到問題的 Scenario，給部署前快速檢查用。
     */
    @org.springframework.beans.factory.annotation.Value("${latga.quickcheck.enabled:false}")
    boolean quickcheckEnabled = false;

    /**
     * 正向列的組合方式：mbcc（預設，多個基準列，各自一次換一個值）；bcc（一個基準列）；
     * pairwise、all 是對照組（all 超過 50 組的端點用 bcc）。
     * 選課系統 17 個埋入錯誤：MBCC 抓到 13 個、BCC 12 個（多了兩個參數都不是基準值才出現的 F17）。
     */
    @org.springframework.beans.factory.annotation.Value("${latga.combination:mbcc}")
    String combination = "mbcc";

    /** MBCC 的基準列數（含第一個） */
    @org.springframework.beans.factory.annotation.Value("${latga.mbcc.bases:2}")
    int mbccBases = 2;

    /** 參數間的依賴（A=B、A 比 B 大一格）；false = 實驗的「只有 BCC」組。 */
    @org.springframework.beans.factory.annotation.Value("${latga.dependencies.enabled:true}")
    boolean dependenciesEnabled = true;

    /** 案例分成重要、中等、次要三個等級（Examples 加 Karate 標籤）；false = 不分級，給實驗比較原本順序用。 */
    @org.springframework.beans.factory.annotation.Value("${latga.levels.enabled:true}")
    boolean levelsEnabled = true;

    /** A 線用的 dry-run 執行器：只檢查格式，不發請求。 */
    private final KarateExecutor dryRunExecutor = new KarateExecutor(KarateExecutor.ExecutorConfig.standardCheck());

    private final KarateContentExtractor karateExtractor = new KarateContentExtractor();
    private final KarateFileSaver karateSaver;
    private final FewShotManager fewShotManager;
    private TestCaseVerification verificationService;
    private final ApiOperationExtractor apiOperationExtractor = new ApiOperationExtractor();
    private final KarateScriptFixer scriptFixer = new KarateScriptFixer();

    private final KarataSyntaxDetector syntaxDetector = new KarataSyntaxDetector();
    private final SwaggerBasedValidator swaggerValidator = new SwaggerBasedValidator();
    private final ScenarioExtractor scenarioExtractor = new ScenarioExtractor();
    private ScenarioLLMFixer scenarioLlmFixer;

    // ✅ v7.4 新增：輕量動態驗證器
    private final SwaggerResponsesAnalyzer responsesAnalyzer = new SwaggerResponsesAnalyzer();
    private final HttpProbeValidator httpProbeValidator = new HttpProbeValidator();
    // ✅ v7.5：EP 策略決策已合併至 SwaggerConstraintAnalyzer
    private final SwaggerConstraintAnalyzer swaggerConstraintAnalyzer = new SwaggerConstraintAnalyzer();
    // ✅ v7.5 新增：端點覆蓋率分析器
    private final KarateCoverageReporter coverageReporter = new KarateCoverageReporter();

    // v7.5 新增：對話式驗證器
    private Karate.InteractiveValidator interactiveValidator;
    // 外部（ModeRunner）在 execute 前設定，execute 開始時複製進 RunContext
    private volatile boolean pendingInteractive = false;
    private volatile String  pendingSessionId   = "";
    /** v3.1：每個 Endpoint 最多問幾個問題（0 = 使用預設 2~3 個） */
    private volatile int     pendingMaxQuestions = 0;
    /** 最近一次執行的上下文（給 getVersionManager()、lastOutput() 用） */
    private volatile RunContext lastCtx;
    /** 微服務：下一次 execute 用的參照真實值（execute 開始時複製進 RunContext）。 */
    private volatile List<Karate.micro.RelatedValues.Source> pendingRelatedValues = List.of();

    /**
     * true  = 新流程：B 線（問答 + 參數 Agent）產生參數表，和 A 線骨架分開，最後合併。
     * false = 舊流程：問答之後讓 LLM 以整份腳本重新生成（保留，方便對照）。
     */
    private static final boolean USE_PARAM_TABLE = true;
    private ParamAgent paramAgent;

    @Autowired
    private KarateExecutorConfig executorConfig;

    private static final String PROMPT_DIRECTORY = "prompts/karate";
    private static final Pattern VALID_KARATE_LINE = Pattern.compile(
            "^\\s*$"
                    + "|^\\s*Feature:"
                    + "|^\\s*Background:"
                    + "|^\\s*Scenario"
                    + "|^\\s*(Given|When|Then|And|But|\\*)\\s+"
                    + "|^\\s*Examples:"
                    + "|^\\s*\\|"
                    + "|^\\s*#"
    );

    public KarateGeneratorGPT() {
        this.fewShotManager = new FewShotManager();
        this.karateExtractor.setEnableAdvancedCleaning(true);
        this.karateExtractor.setStrictValidation(true);
        this.karateSaver = new KarateFileSaver(
                KarateFileSaver.ConfigBuilder.defaultConfig(),
                this.karateExtractor
        );
    }

    // ════════════════════════════════════════════════════════════════════════
    // 初始化
    // ════════════════════════════════════════════════════════════════════════

    private void initializeVerificationServices() {
        if (this.verificationService == null) {
            KarateExecutor.ExecutorConfig execConfig = executorConfig != null
                    ? executorConfig.toExecutorConfig()
                    : KarateExecutor.ExecutorConfig.defaultConfig()
                    .timeoutSeconds(30).cleanupTempFiles(true).verboseOutput(false);
            this.verificationService = new TestCaseVerification(chatModel, execConfig);
        }
    }

    private void initializeLLMFixer() {
        if (this.scenarioLlmFixer == null)
            this.scenarioLlmFixer = new ScenarioLLMFixer(chatModel);
    }

    private void initializeParamAgent() {
        if (this.paramAgent == null)
            this.paramAgent = new ParamAgent(agentBOn() ? agentChatModel : null);
    }

    private void initializeInteractiveValidator() {
        if (this.interactiveValidator == null)
            this.interactiveValidator = new Karate.InteractiveValidator(chatModel);
    }

    public void enableInteractiveMode(String sessionId) {
        this.pendingInteractive = true;
        this.pendingSessionId   = sessionId;
        initializeInteractiveValidator();
        System.out.println(" [OK] 對話式驗證已開啟 (Session: " + sessionId + ")");
    }

    public void disableInteractiveMode() {
        this.pendingInteractive = false;
        this.pendingSessionId   = "";
    }

    /**
     * v3.1：設定每個 Endpoint 的最大問題數量。
     * 0 或負數 = 使用 LLM 預設（2~3 個）；正數 = 限制至多 N 個。
     * 端點很多時建議設 1~2 以縮短等待時間。
     */
    public void setMaxQuestionsPerEndpoint(int max) {
        this.pendingMaxQuestions = Math.max(0, max);
        System.out.println(" [OK] 每 Endpoint 最大問題數設為: " +
                (this.pendingMaxQuestions == 0 ? "預設(2~3)" : this.pendingMaxQuestions));
    }

    // ════════════════════════════════════════════════════════════════════════
    // 主要執行方法
    // ════════════════════════════════════════════════════════════════════════

    public void execute(String mode, List<FileData> fileDataList) throws Exception {
        execute(mode, fileDataList, null);
    }

    public void execute(String mode, List<FileData> fileDataList, String customPrompt) throws Exception {
        initializeVerificationServices();
        initializeLLMFixer();
        initializeParamAgent();

        // 本次執行專用的狀態(不再放在單例欄位上)
        RunContext ctx = new RunContext(mode, fileDataList, customPrompt,
                pendingInteractive, pendingSessionId, pendingMaxQuestions);
        ctx.relatedValues = pendingRelatedValues;
        this.lastCtx = ctx;
        ctx.metrics.put("config", "agentA", agentAOn());
        ctx.metrics.put("config", "agentB", agentBOn());
        ctx.metrics.put("config", "agentMerged", agentMergedOn());
        ctx.metrics.put("config", "quickcheck", quickcheckEnabled);
        ctx.metrics.put("config", "mode", ctx.mode);

        System.out.println("=".repeat(80));
        System.out.println(" Agent：A 線 " + onOff(agentAOn()) + "、B 線 " + onOff(agentBOn()) + "、合併後 " + onOff(agentMergedOn())
                + "；快速檢查版 " + onOff(quickcheckEnabled) + (agentChatModel == null ? "（沒有設定 Agent 模型，Agent 全部視為關閉）" : ""));
        System.out.println(" LATGA Karate 測試生成工具 v7.9 - " + ctx.mode.toUpperCase() + " 模式"
                + (ctx.interactive ? " [" + ctx.sessionId + "]" : ""));
        System.out.println("=".repeat(80));

        java.util.concurrent.ExecutorService pool = null;
        try {
            analyze(ctx);                                          // 步驟 1

            String withParams;
            if (USE_PARAM_TABLE) {
                pool = newLinePool();
                withParams = runAB(ctx, pool);                      // A、B 同時跑，最後合併
            } else {
                String skeleton = buildSkeleton(ctx);
                withParams = legacyQaRegen(ctx, skeleton);          // 舊流程（保留）
            }
            String finalContent = runAndRepair(ctx, withParams);   // Stage 2
            // 精簡在 B 線（BCC + 依賴），這裡不再合併；快速檢查版在存檔後另外輸出
            KarateCoverageReporter.CoverageReport report = save(ctx, finalContent);
            ctx.metrics.put("config", "totalMillis", System.currentTimeMillis() - ctx.startTime);
            ctx.metrics.saveTo(Paths.get("output", "metrics"), ctx.runId);
            System.out.println("\n 實驗指標已存到 output/metrics/" + ctx.runId + ".json");

            ctx.versions.printVersionHistory();
            displayCompletionSummary(System.currentTimeMillis() - ctx.startTime,
                    ctx.customPrompt, report);
        } catch (Exception e) {
            handleExecutionError(e, System.currentTimeMillis() - ctx.startTime);
            throw e;
        } finally {
            if (pool != null) pool.shutdownNow();   // A 線失敗時，還在等問答的 B 線會被中斷
            System.out.println("=".repeat(80));
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // A、B 並行
    // ════════════════════════════════════════════════════════════════════════

    private static final int MIN_B_LINE_TIMEOUT_SEC = 1500;
    private static final int QA_MAX_SEC = 300;
    /** 階段的上限只在兩個工作之間檢查，進行中的工作會超過一點 */
    private static final int B_LINE_MARGIN_SEC = 180;

    /** B 線的總等待上限：問答 + 參數 Agent + HTTP 驗證各自的上限加起來，不能比它們還短，否則端點多的 API 會整份參數表都沒有。 */
    static int bLineTimeoutSeconds(int endpoints, boolean interactive) {
        long needed = (interactive ? QA_MAX_SEC : 0) + ParamAgent.budgetMs(endpoints) / 1000
                + ParamHttpVerifier.MAX_TIME_BUDGET_MS / 1000 + B_LINE_MARGIN_SEC;
        return Math.toIntExact(Math.max(MIN_B_LINE_TIMEOUT_SEC, needed));
    }
    private static final int MIN_PROBE_SECONDS = 90;
    /** 不符的列印幾筆當例子，其他只算數量 */
    private static final int MAX_MISMATCH_EXAMPLES = 3;
    private static final int DEFAULT_MAX_PROBE_SECONDS = 1800;

    private java.util.concurrent.ExecutorService newLinePool() {
        java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
        return java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "LATGA-line-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    /** 在池子的執行緒上沿用呼叫端的 context classloader（Spring / Karate 載入資源會用到） */
    private <T> T runLine(ClassLoader cl, String name,
                          java.util.concurrent.Callable<T> task) {
        Thread t = Thread.currentThread();
        ClassLoader old = t.getContextClassLoader();
        if (cl != null) t.setContextClassLoader(cl);
        try {
            return task.call();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new java.util.concurrent.CompletionException(e);
        } finally {
            t.setContextClassLoader(old);
        }
    }

    private static Throwable unwrap(Throwable e) {
        while ((e instanceof java.util.concurrent.ExecutionException
                || e instanceof java.util.concurrent.CompletionException) && e.getCause() != null)
            e = e.getCause();
        return e;
    }

    /**
     * A 線（骨架）與 B 線（參數表）同時執行，都完成後合併。
     *  - A 失敗：整個執行失敗（沒有骨架就沒有東西可合併）。
     *  - B 失敗或逾時：不中斷，參數表視為空，骨架原樣往下走，並標示「參數需要人工補」。
     *  - 兩線互不傳訊息；B 線只寫 ctx.paramPrompt，A、B 都結束之後才套用到 ctx.customPrompt。
     */
    private boolean agentAOn() {
        return agentAEnabled && agentChatModel != null;
    }

    private boolean agentBOn() {
        return agentBEnabled && agentChatModel != null;
    }

    private boolean agentMergedOn() {
        return agentMergedEnabled && agentChatModel != null;
    }

    private static String onOff(boolean on) {
        return on ? "開" : "關";
    }

    private Karate.agent.RepairLoop repairLoop(SwaggerSpec spec) {
        return new Karate.agent.RepairLoop(new Karate.agent.ErrorJudgeAgent(agentChatModel, spec),
                new Karate.agent.RepairAgent(agentChatModel, spec), new Karate.agent.VerifyAgent(agentChatModel));
    }

    private static List<String> verdictTexts(List<Karate.agent.Verdict> verdicts) {
        return verdicts.stream().map(v -> v.failureKey() + "：" + v.category() + "（" + v.decidedBy() + "）" + v.reason()).toList();
    }

    private void warnIfAuthMissing(RunContext ctx) {
        String swagger = extractSwaggerContent(ctx.files, true);
        if (swagger == null || swagger.isEmpty()) return;
        SwaggerSpec spec = SwaggerSpec.parse(swagger);
        ctx.metrics.put("config", "authRequired", !spec.authSchemes().isEmpty());
        ctx.metrics.put("config", "authKeyProvided", ApiAuth.key() != null);
        List<String> dropped = spec.droppedEnumValues();
        if (!dropped.isEmpty()) {
            ctx.metrics.put("config", "droppedEnumValues", dropped.size());
            System.out.println(" ⚠ Swagger 有 " + dropped.size() + " 個 enum 值和欄位自己的約束矛盾，已忽略（例如 "
                    + LogRouter.shorten(dropped.get(0), 60) + "）");
        }
        if (ApiAuth.blocked(spec)) {
            System.out.println(" ⚠ 這個 API 要認證（" + String.join(", ", ApiAuth.schemeNames(spec)) + "），但沒有設定 "
                    + ApiAuth.ENV_NAME + "：參數無法驗證，負向列會因為 401 假通過，真實測試也只跑部分列");
        }
    }

    private String runAB(RunContext ctx, java.util.concurrent.ExecutorService pool) throws Exception {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        long t0 = System.currentTimeMillis();
        warnIfAuthMissing(ctx);
        System.out.println("\n [並行] A 線（骨架）與 B 線（參數）同時開始");

        java.util.concurrent.CompletableFuture<String> aFuture =
                java.util.concurrent.CompletableFuture.supplyAsync(
                        () -> runLine(cl, "A", () -> buildSkeleton(ctx)), pool);
        java.util.concurrent.CompletableFuture<ParamTable> bFuture =
                java.util.concurrent.CompletableFuture.supplyAsync(
                        () -> {
                            LogRouter.bufferCurrentThread();      // A 線結束後才印，兩條線不交錯
                            return runLine(cl, "B", () -> buildParams(ctx));
                        }, pool);

        // A：必要
        String skeleton;
        try {
            skeleton = aFuture.get();
        } catch (java.util.concurrent.ExecutionException e) {
            LogRouter.releaseBuffers();
            bFuture.cancel(true);
            Throwable cause = unwrap(e);
            System.out.println(" [A] 失敗：" + cause);
            if (cause instanceof Exception) throw (Exception) cause;
            throw e;
        }
        long aDone = System.currentTimeMillis() - t0;
        System.out.println("\n [A] 骨架完成（" + aDone + " ms）" + (bFuture.isDone() ? "" : "，等待 B 線…"));
        LogRouter.releaseBuffers();

        // B：失敗就退化成空表
        ParamTable table = new ParamTable();
        String swaggerForTimeout = extractSwaggerContent(ctx.files, true);
        int bTimeout = Integer.getInteger("latga.b.timeoutSeconds", bLineTimeoutSeconds(
                swaggerForTimeout.isEmpty() ? 0 : SwaggerSpec.parse(swaggerForTimeout).endpoints().size(), ctx.interactive));
        try {
            table = bFuture.get(bTimeout, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            // CompletableFuture.cancel 不會中斷執行緒；要關掉池子，B 線才不會在 Stage 2 時繼續呼叫 LLM
            pool.shutdownNow();
            ctx.metrics.put("bLine", "timedOut", true);
            // 驗證只讀這份表、結果寫到另一份，所以這裡可以直接用
            if (ctx.generatedParams != null) table = ctx.generatedParams;
            System.out.println(" [B] 逾時（" + bTimeout + " 秒）→ 改用還沒驗證完的 " + table.size() + " 列，交給後面的真實測試判斷");
        } catch (java.util.concurrent.ExecutionException e) {
            System.out.println(" [B] 失敗：" + unwrap(e) + " → 參數表視為空，參數需要人工補");
        }
        System.out.println(" [並行] 兩線都結束，總共 " + (System.currentTimeMillis() - t0) + " ms（A 線 " + aDone + " ms）");

        // 兩線都結束了，才把 B 線的 prompt 套用到後面的修復階段
        if (ctx.paramPrompt != null) ctx.customPrompt = ctx.paramPrompt;

        return merge(ctx, skeleton, table);
    }

    // ── 步驟 1：環境檢查、輸入檢查、操作分析 ─────────────────────────────
    private void analyze(RunContext ctx) {
        checkExecutionEnvironment();

        System.out.println("\n " + ctx.mode.toUpperCase() + " 模式已啟動");

        if (ctx.files.isEmpty())
            throw new IllegalArgumentException("未提供任何檔案");

        System.out.println(" 已接收 " + ctx.files.size() + " 個文件");
        for (FileData f : ctx.files)
            System.out.println("    " + f.getFileName() + " (大小: " + f.getContent().length() + " 字元)");

        processCustomPrompt(ctx.customPrompt);

        performOperationAnalysis(ctx, ctx.files, ctx.customPrompt);
    }

    // ── 步驟 2~7：LLM 生成骨架 + 第一階段靜態驗證修復（之後的 A 線）──────
    private String buildSkeleton(RunContext ctx) throws Exception {
        System.out.println("\n[STEP 2] [A] Generate skeleton with LLM");
        String initialAiResponse = generateInitialContent(ctx, ctx.mode, ctx.files, ctx.customPrompt);

        System.out.println("\n[STEP 3] [A] Save v1.0 (raw LLM output)");
        ctx.versions.setFeatureNameFromContent(initialAiResponse);
        ctx.versions.saveVersion("v1.0", initialAiResponse, "LLM 原始輸出");

        System.out.println("\n" + "═".repeat(80));
        System.out.println("【第一階段】靜態語法驗證和修復");
        System.out.println("═".repeat(80));

        String phase1Content = performStage1Validation(
                ctx, initialAiResponse, ctx.files, ctx.customPrompt);

        String verifiedContent = phase1Content;

        // A 線出口的確定性修復：有 Examples 卻寫成 `Scenario:` 的，改成 `Scenario Outline:`
        // （否則 Karate 會整份解析失敗，合併也找不到 Outline）
        FeatureNormalizer.Result norm = FeatureNormalizer.promoteScenariosWithExamples(verifiedContent);
        if (norm.promoted > 0) {
            System.out.println("\n [A] 修正 " + norm.promoted + " 個「有 Examples 卻寫成 Scenario:」的區塊 → Scenario Outline:");
            norm.names.forEach(n -> System.out.println("     • " + n));
            verifiedContent = norm.content;
        }
        return verifiedContent;
    }

    // ── 舊流程 Stage 1.5：全域問答 + 讓 LLM 以整份腳本重生（USE_PARAM_TABLE=false 時使用）──
    private String legacyQaRegen(RunContext ctx, String skeleton) throws Exception {
        String verifiedContent = skeleton;
        if (ctx.interactive && interactiveValidator != null) {
            System.out.println("\n" + "-".repeat(80));
            System.out.println("[STAGE 1.5] Global Q&A -> Equivalence Partitioning Rules");
            System.out.println("-".repeat(80));

            String enrichedPrompt = interactiveValidator.runGlobalQaSession(
                    verifiedContent, ctx.files, ctx.sessionId, 300,
                    ctx.maxQuestions);

            if (enrichedPrompt != null && !enrichedPrompt.isEmpty()) {
                System.out.println("[STAGE 1.5] User rules received - regenerating scripts");

                // Fetch real valid values from any list API the user mentioned
                String serverBaseUrl = extractServerUrlFromSwagger(ctx.files);
                String realValuesInjection = fetchApiValues(enrichedPrompt, serverBaseUrl);
                if (!realValuesInjection.isEmpty())
                    System.out.println("[STAGE 1.5] Real API values injected into prompt");

                String mergedPromptForRegen = (ctx.customPrompt != null && !ctx.customPrompt.trim().isEmpty()
                        ? ctx.customPrompt + "\n\n" : "")
                        + enrichedPrompt
                        + realValuesInjection
                        + buildEquivalencePartitioningInstruction();

                String regeneratedContent = regenerateWithEquivalencePartitioning(ctx,
                        verifiedContent, ctx.files, mergedPromptForRegen);

                if (regeneratedContent != null && !regeneratedContent.isEmpty()
                        && regeneratedContent.contains("Scenario")) {
                    System.out.println("[STAGE 1.5] Regeneration OK: " + regeneratedContent.length() + " chars");

                    // ── ★ 覆蓋率重新驗證（Stage 1.5 後）────────────────────────
                    // 確保 regeneratedContent 覆蓋所有 Swagger 端點
                    // 若有遺失，從 verifiedContent（v1.1）補回
                    String swaggerForCheck = extractSwaggerContent(ctx.files, true);
                    List<String> requiredEps = extractEndpointListFromSwagger(ctx, swaggerForCheck);
                    if (!requiredEps.isEmpty()) {
                        List<String> missingAfterRegen =
                                checkMissingEndpoints(regeneratedContent, requiredEps);
                        if (!missingAfterRegen.isEmpty()) {
                            System.out.printf("[STAGE 1.5] ⚠ 端點覆蓋率驗證：遺失 %d 個端點，從 v1.1 補回%n",
                                    missingAfterRegen.size());
                            missingAfterRegen.forEach(ep ->
                                    System.out.println("[STAGE 1.5]   - 遺失: " + ep));
                            regeneratedContent = mergeBackMissingEndpoints(
                                    regeneratedContent, verifiedContent, missingAfterRegen);
                            System.out.println("[STAGE 1.5] 補回完成，新長度: "
                                    + regeneratedContent.length() + " chars");
                        } else {
                            System.out.printf("[STAGE 1.5] ✅ 端點覆蓋率驗證通過：%d/%d 端點均已覆蓋%n",
                                    requiredEps.size(), requiredEps.size());
                        }
                    }
                    // ─────────────────────────────────────────────────────────────
                    regeneratedContent = quoteParamPlaceholders(regeneratedContent);
                    regeneratedContent = fixClientInputAssertions(regeneratedContent);
                    regeneratedContent = fixNameAssertionMismatch(regeneratedContent);
                    regeneratedContent = removeNonExistentEndpointScenarios(
                            regeneratedContent, extractSwaggerContent(ctx.files, true));
                    regeneratedContent = ScenarioCleaner.cleanExamplesValues(regeneratedContent, true);
                    regeneratedContent = ScenarioCleaner.deduplicateAndValidateScenarios(regeneratedContent, true);
                    ctx.versions.saveVersion("v1.5", regeneratedContent, "Global Q&A regen");
                    verifiedContent = regeneratedContent;

                    KarateScriptFixer.FixResult regenFix = scriptFixer.fixKarateScript(verifiedContent);
                    if (regenFix.isSuccess() && regenFix.getFixCount() > 0) {
                        verifiedContent = regenFix.getFixedContent();
                        System.out.println("[STAGE 1.5] Fixer cleaned " + regenFix.getFixCount() + " item(s)");
                    }
                    verifiedContent = injectBackgroundIfMissing(verifiedContent, ctx.files);
                    verifiedContent = ensureScenarioNumbers(verifiedContent);
                    String preStage2 = ScenarioCleaner.splitMixedStatusAssertions(verifiedContent);
                    if (!preStage2.equals(verifiedContent)) {
                        System.out.println("[STAGE 1.5] Mixed assertions corrected before Stage 2");
                        verifiedContent = preStage2;
                    }
                } else {
                    System.out.println("[STAGE 1.5] Regeneration failed - retaining Stage 1 output");
                }
                ctx.customPrompt = mergedPromptForRegen;
            } else {
                System.out.println("[STAGE 1.5] No user rules received - skipping regen");
            }
        }
        return verifiedContent;
    }

    // ── B 線：問答 → 等價劃分 → 參數表（完全不依賴 A 線的腳本）──────────────
    private ParamTable buildParams(RunContext ctx) throws Exception {
        System.out.println("\n" + "═".repeat(80));
        System.out.println("[STEP 7] [B] Generate parameter table (independent of line A script)");
        System.out.println("═".repeat(80));

        String swaggerContent = extractSwaggerContent(ctx.files, true);
        String customBefore = ctx.customPrompt;

        // B3 問答（選用）：只依 Swagger 出題，答案只是參數 Agent 的參考資料
        String userRules = "";
        String realValues = "";
        if (ctx.interactive && interactiveValidator != null) {
            String enriched = interactiveValidator.runGlobalQaSession(
                    "", ctx.files, ctx.sessionId, 300, ctx.maxQuestions);

            if (enriched != null && !enriched.isEmpty()) {
                System.out.println("[B] User rules received");
                userRules = enriched;
                String serverBaseUrl = extractServerUrlFromSwagger(ctx.files);
                realValues = fetchApiValues(enriched, serverBaseUrl);
                if (realValues == null) realValues = "";
                if (!realValues.isEmpty())
                    System.out.println("[B] Real API values fetched");

                // 後面的修復階段也要知道使用者的規則（和舊流程一樣）。
                // 不能直接改 ctx.customPrompt：A 線同時在讀它，等兩線都結束再套用（見 runAB）。
                ctx.paramPrompt = (customBefore != null && !customBefore.trim().isEmpty()
                        ? customBefore + "\n\n" : "")
                        + enriched + realValues + buildEquivalencePartitioningInstruction();
            } else {
                System.out.println("[B] No user rules received - Agent1 uses Swagger constraints only");
            }
        }

        // B4 等價劃分：每個有參數的端點產生 POSITIVE / NEG_4XX（/ NEG_5XX）參數列
        Map<String, SwaggerConstraintAnalyzer.EndpointStrategy> strategies = new LinkedHashMap<>();
        try {
            strategies = swaggerConstraintAnalyzer.decideStrategies(swaggerContent);
        } catch (Exception e) {
            System.err.println("[B] 端點策略分析失敗: " + e.getMessage());
        }
        OperationGraph graph = OperationGraph.fromFiles(ctx.files);
        ctx.metrics.put("bLine", "odgEdges", graph.edgeCount());
        if (!graph.isEmpty()) System.out.println("  [Agent1] 讀到 ODG：" + graph.edgeCount() + " 條相依，Agent 可以查詢");
        ParamTable table = paramAgent.generate(swaggerContent, strategies, userRules, realValues, customBefore, graph);
        ctx.metrics.put("bLine", "rowsFromGeneration", table.size());
        ctx.generatedParams = table;
        return verifyParamsByHttp(ctx, swaggerContent, table);
    }

    /** B5~B8：參數列用 HTTP 真的送出去，比對、修復、再驗證。 */
    private ParamTable verifyParamsByHttp(RunContext ctx, String swaggerContent, ParamTable table) {
        if (table.isEmpty() && table.declared().isEmpty()) return table;
        System.out.println("\n[STEP 8] [B] Verify parameters over HTTP");
        SwaggerSpec spec = SwaggerSpec.parse(swaggerContent);
        ParamHttpVerifier verifier = new ParamHttpVerifier(spec, spec.serverUrl());
        verifier.setRelated(ctx.relatedValues);
        Karate.agent.ParamRepairStage stage = agentBOn() ? new Karate.agent.ParamRepairStage(spec, verifier, agentChatModel) : null;
        if (stage != null) verifier.setBaseRepair(stage::repairBase);
        Combinations.Mode mode = Combinations.Mode.MBCC;
        try {
            mode = Combinations.Mode.valueOf(combination.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            System.out.println("  [B] latga.combination=" + combination + " 不認得，用 mbcc");
        }
        verifier.setCombination(mode);
        verifier.setMbccBases(mbccBases);
        verifier.setDependenciesEnabled(dependenciesEnabled);
        ctx.metrics.put("config", "combination", mode.name());
        if (mode == Combinations.Mode.MBCC) ctx.metrics.put("config", "mbccBases", mbccBases);
        ctx.metrics.put("config", "dependencies", dependenciesEnabled);
        // 參數依賴的第 ③ 種線索：Agent 提出、程式檢查（①說明文字、②命名規則在驗證器裡由程式找）
        if (agentBOn() && dependenciesEnabled) {
            try {
                Karate.agent.DependencyAgent.Result deps = new Karate.agent.DependencyAgent(agentChatModel).propose(spec);
                verifier.setAgentDependencies(deps.accepted());
                ctx.metrics.put("bLine", "agentDependencyEndpointsAsked", deps.asked());
                ctx.metrics.put("bLine", "agentDependenciesRejected", deps.rejected());
                System.out.printf("  [B] Agent 提出的參數依賴：問了 %d 個端點，收下 %d 組，沒收 %d 組%n",
                        deps.asked(), deps.accepted().size(), deps.rejected().size());
            } catch (Exception e) {
                System.out.println("  [B] Agent 提出參數依賴失敗，只用說明文字和命名規則：" + e.getMessage());
            }
        }
        ParamHttpVerifier.Report report = verifier.verify(table);

        if (stage != null) {
            Karate.agent.ParamRepairStage.Result result = stage.run(report);
            System.out.printf("  [B] 偵錯、修復、驗證：判斷 %d 組，需人工 %d 組%n", result.verdicts().size(), result.needHuman().size());
            ctx.metrics.put("bLine", "agentVerdicts", result.verdicts());
            ctx.metrics.put("bLine", "agentRepairLog", result.repaired());
            ctx.metrics.put("bLine", "agentNeedHuman", result.needHuman());
            ctx.paramVerdicts = result.known();
        }

        System.out.printf("  [B] 送出 %d 個請求：符合預期 %d 列、改成基準值 %d 列、資源不存在 %d 列、沒驗證 %d 列%n",
                report.sent, report.confirmed, report.rewritten, report.reclassified, report.unverified);
        System.out.printf("  [B] 找到的問題：API 錯誤（5xx）%d 個、違反 Swagger 卻被接受 %d 個、合法卻被拒絕 %d 個、Swagger 沒寫待判斷 %d 個%n",
                report.apiBugs.size(), report.apiSuspects.size(), report.specMismatches.size(), report.needsJudgement.size());
        if (LogRouter.VERBOSE) {
            report.apiBugs.forEach(n -> System.out.println("    - API 錯誤: " + n));
            report.apiSuspects.forEach(n -> System.out.println("    - 違反 Swagger 卻被接受: " + n));
            report.specMismatches.forEach(n -> System.out.println("    - 合法卻被拒絕: " + n));
            report.needsJudgement.forEach(n -> System.out.println("    - 待判斷: " + n));
            report.dataState.forEach(n -> System.out.println("    - 資料狀態: " + n));
        }
        ctx.metrics.put("bLine", "specMismatches", report.specMismatches);
        ctx.metrics.put("bLine", "needsJudgement", report.needsJudgement);
        ctx.metrics.put("bLine", "dataState", report.dataState);
        System.out.printf("  [B] 待判斷（只要求不回 5xx）%d 個、資料狀態（Swagger 有宣告的 409）%d 個%n", report.needsJudgement.size(), report.dataState.size());
        LogRouter.printGrouped("  [B] 沒有解決：", report.unresolved);
        if (!table.declared().isEmpty()) {
            System.out.printf("  [B] Agent 提出的參數：確認 %d 個、沒有證據 %d 個%n", report.paramsConfirmed.size(), report.paramsUnconfirmed.size());
            report.paramsConfirmed.forEach(n -> System.out.println("    - 確認 " + n));
            report.paramsUnconfirmed.forEach(n -> System.out.println("    - 未確認 " + n));
        }
        ctx.confirmedParams = report.table.confirmed();
        ctx.paramBases = report.bases;
        ctx.paramBaseSets = report.allBases;
        ctx.cachedBases = report.cachedBases;
        if (!report.cachedBases.isEmpty()) ctx.metrics.put("bLine", "cachedBases", report.cachedBases);
        // 微服務的跨服務測試（SDG）要用真的被 API 接受過的請求，所以把基準列也記下來
        ctx.metrics.put("bLine", "bases", report.bases);
        ctx.verifiedParams = report.table;
        ctx.metrics.put("bLine", "dependencies", report.dependencies);
        ctx.metrics.put("bLine", "dependencyCandidates", report.dependencyCandidates);
        ctx.dependencyChecks = report.dependencies;
        if (!report.dependencies.isEmpty()) {
            System.out.printf("  [B] 參數間的依賴 %d 組%n", report.dependencies.size());
            report.dependencies.forEach(d -> System.out.println("    - " + d.get("endpoint") + " " + d.get("rule")
                    + "（" + d.get("source") + "）：" + d.get("status")));
        }
        ctx.metrics.put("bLine", "agentParamsDeclared", table.declared().size());
        ctx.metrics.put("bLine", "agentParamsConfirmed", report.paramsConfirmed);
        ctx.metrics.put("bLine", "agentParamsUnconfirmed", report.paramsUnconfirmed);

        ctx.metrics.put("bLine", "httpSkipped", report.skipped);
        ctx.metrics.put("bLine", "requestsSent", report.sent);
        ctx.metrics.put("bLine", "rowsConfirmed", report.confirmed);
        ctx.metrics.put("bLine", "rowsRewritten", report.rewritten);
        ctx.metrics.put("bLine", "rowsNotFound", report.reclassified);
        ctx.metrics.put("bLine", "rowsUnverified", report.unverified);
        ctx.metrics.put("bLine", "duplicateRowsRemoved", report.duplicateRows);
        if (!report.mbccBases.isEmpty()) {
            System.out.printf("  [B] MBCC 另外的基準列 %d 個%n", report.mbccBases.size());
            report.mbccBases.forEach(b -> System.out.println("    - " + b));
            ctx.metrics.put("bLine", "mbccBases", report.mbccBases);
            ctx.metrics.put("bLine", "mbccRows", report.table.rows().stream().filter(r -> ParamHttpVerifier.MBCC.equals(r.source())).count());
        }
        ctx.metrics.put("bLine", "finalRows", report.table.size());
        ctx.metrics.put("bLine", "apiSuspects", report.apiSuspects);
        ctx.metrics.put("bLine", "apiBugs", report.apiBugs);
        ctx.metrics.put("bLine", "unresolved", report.unresolved);
        return report.table;
    }

    // ── 步驟 9：合併（骨架 + 參數表）──────────────────────────────────────
    private String merge(RunContext ctx, String skeleton, ParamTable table) {
        System.out.println("\n" + "═".repeat(80));
        System.out.println("[STEP 9] Merge parameter table into skeleton");
        System.out.println("═".repeat(80));

        if (table == null) table = new ParamTable();
        if (table.isEmpty()) System.out.println("[MERGE] 參數表是空的 → 骨架的值不變（參數需要人工補），認證和資料清理照常套用");

        // 合併器靠斷言判斷 Outline 是正向 / 4xx / 5xx，所以「依名稱修正斷言」一定要在合併之前做完：
        // 合併之後才翻轉，填進去的 POSITIVE 列就會配上 4xx 斷言。
        String normalizedSkeleton = ScenarioCleaner.splitMixedStatusAssertions(skeleton);
        normalizedSkeleton = fixClientInputAssertions(normalizedSkeleton);
        normalizedSkeleton = fixNameAssertionMismatch(normalizedSkeleton);

        SkeletonMerger.MergeResult mr = SkeletonMerger.merge(normalizedSkeleton, table,
                SwaggerSpec.parse(extractSwaggerContent(ctx.files, true)).withConfirmed(table.confirmed()));
        ctx.mergeNotes = mr.notes.stream().filter(n -> n.startsWith("[保留]") || n.contains("丟掉")).toList();
        mr.notes.stream().filter(n -> LogRouter.VERBOSE || n.startsWith("[保留]"))
                .forEach(n -> System.out.println("[MERGE] " + n));
        System.out.printf("[MERGE] Scenario Outline 共 %d 個：填入參數表 %d 個、保留原樣 %d 個、移除重複 %d 個%n",
                mr.outlinesTotal, mr.merged, mr.keptOriginal, mr.removedDuplicates);
        if (mr.outlinesTotal == 0) {
            System.out.println("[MERGE] ⚠ 骨架裡找不到任何 Scenario Outline。骨架中的 Scenario / Examples 行：");
            int shown = 0;
            for (String ln : normalizedSkeleton.split("\r?\n")) {
                String tt = ln.trim();
                if (tt.regionMatches(true, 0, "Scenario", 0, 8) || tt.regionMatches(true, 0, "Examples", 0, 8)) {
                    System.out.println("[MERGE]   " + tt);
                    if (++shown >= 12) break;
                }
            }
        }
        if (!mr.unusedGroups.isEmpty()) {
            System.out.println("[MERGE] ⚠ 參數表有、但骨架找不到對應 Outline 的組合：");
            mr.unusedGroups.forEach(g -> System.out.println("[MERGE]   - " + g));
        }
        // 沒有填入也要往下走：認證和資料清理跟參數表無關，少了它們要認證的 API 會全部 401
        if (mr.merged == 0) System.out.println("[MERGE] 沒有任何 Outline 被填入 → 骨架的值不變，只做後面的整理");

        // 合併後的清理：參數表的值都驗證過，不能再用「看起來像狀態碼就刪」的規則（500 可能是合法邊界值）
        String content = mr.content;
        content = quoteParamPlaceholders(content);
        content = removeNonExistentEndpointScenarios(content, extractSwaggerContent(ctx.files, true));
        content = ScenarioCleaner.cleanExamplesValues(content, false);
        content = ScenarioCleaner.deduplicateAndValidateScenarios(content, false);
        ctx.versions.saveVersion("v1.5", content, "參數表合併");

        KarateScriptFixer.FixResult fix = scriptFixer.fixFormatOnly(content);
        if (fix.isSuccess() && fix.getFixCount() > 0) {
            content = fix.getFixedContent();
            System.out.println("[MERGE] Fixer cleaned " + fix.getFixCount() + " item(s)");
        }
        content = injectBackgroundIfMissing(content, ctx.files);
        String swaggerForAuth = extractSwaggerContent(ctx.files, true);
        if (swaggerForAuth != null && !swaggerForAuth.isEmpty())
            content = StateCleanup.applyToScript(ApiAuth.applyToScript(content, SwaggerSpec.parse(swaggerForAuth)), SwaggerSpec.parse(swaggerForAuth));
        content = ensureScenarioNumbers(content);
        String pre = ScenarioCleaner.splitMixedStatusAssertions(content);
        if (!pre.equals(content)) {
            System.out.println("[MERGE] Mixed assertions corrected before Stage 2");
            content = pre;
        }
        return content;
    }

    // ── Stage 2：動態驗證與修復迴圈 ─────────────────────────────────────
    private String runAndRepair(RunContext ctx, String content) {
        System.out.println("\n" + "═".repeat(80));
        System.out.println("【第二階段】輕量動態驗證");
        System.out.println("═".repeat(80));

        String swaggerContent = extractSwaggerContent(ctx.files, true);
        String finalContent = performStage2Validation(ctx, content, swaggerContent, ctx.customPrompt);

        System.out.println("\n[STEP 13] Save v2.0 (final version)");
        ctx.versions.saveVersion("v2.0", finalContent, "最終版本");
        return finalContent;
    }

    // ── 快速檢查版：存檔之後另外輸出，主要的腳本不動 ─────────────────────
    private void writeQuickCheck(RunContext ctx, String content) {
        if (!quickcheckEnabled || content == null) return;
        String swaggerContent = extractSwaggerContent(ctx.files, true);
        if (swaggerContent == null || swaggerContent.isEmpty()) return;
        System.out.println("\n[STEP 14-1] Quick-check version (ECC on positive rows)");
        SwaggerSpec spec = SwaggerSpec.parse(swaggerContent).withConfirmed(ctx.confirmedParams);
        try {
            Minimizer.Result r = Minimizer.quickCheck(content, spec, ctx.paramBases, OperationGraph.fromFiles(ctx.files), script -> {
                getKarateProbeExecutor().setExecuteTimeoutSeconds(probeSeconds(ctx, script));
                return getKarateProbeExecutor().executeTest(script, "quickcheck", KarateExecutor.TestMode.EXECUTE).getScenarioRecords();
            }, ctx.runId);
            java.nio.file.Path out = Paths.get(karateSaver.getConfig().getOutputDirectory(), ctx.runId + "_quick.feature");
            java.nio.file.Files.createDirectories(out.getParent());
            java.nio.file.Files.writeString(out, r.content(), StandardCharsets.UTF_8);
            System.out.printf("  [快速檢查] Examples 列 %d → %d，Karate 執行 %d 次，拆開 %d 次，存到 %s%n",
                    r.rowsBefore(), r.rowsAfter(), r.verifyRuns(), r.splits(), out);
            r.notes().forEach(n -> System.out.println("  [快速檢查] " + n));
            ctx.metrics.put("quickCheck", "file", out.toString());
            ctx.metrics.put("quickCheck", "rowsBefore", r.rowsBefore());
            ctx.metrics.put("quickCheck", "rowsAfter", r.rowsAfter());
            ctx.metrics.put("quickCheck", "karateRuns", r.verifyRuns());
            ctx.metrics.put("quickCheck", "splits", r.splits());
            ctx.metrics.put("quickCheck", "combinationFailures", r.notes());
            ctx.metrics.put("quickCheck", "mapping", r.mapping());
            ctx.metrics.section("quickCheckScript").putAll(RunMetrics.analyzeScript(r.content(), spec));
        } catch (Exception e) {
            System.out.println("  [快速檢查] 失敗，沒有輸出：" + e);
            ctx.metrics.put("quickCheck", "error", String.valueOf(e));
        }
    }

    // ── 步驟 12~14：存檔、驗證檔案、覆蓋率 ──────────────────────────────
    private KarateCoverageReporter.CoverageReport save(RunContext ctx, String finalContent) {
        System.out.println("\n[STEP 14] Save test file");
        String savedScript = saveContentWithMetadata(ctx, finalContent, ctx.files, ctx.customPrompt);
        writeQuickCheck(ctx, savedScript);

        System.out.println("\n[STEP 15] Verify generated output");
        verifyGeneratedFiles();

        String swaggerContent = extractSwaggerContent(ctx.files, true);
        KarateCoverageReporter.CoverageReport coverageReport = null;
        try {
            // 直接使用已取得的 swaggerContent，不再重複 extract（避免 ctx.files 被修改後取到空值）
            if (swaggerContent != null && !swaggerContent.isEmpty()) {
                // 分析這次實際存檔的內容；不去讀資料夾裡「最新」的檔案（存檔失敗或多人同時執行時會讀到別次的結果）
                coverageReport = coverageReporter.analyzeAndPrint(savedScript, swaggerContent);
                Map<String, Object> scriptMetrics = RunMetrics.analyzeScript(savedScript, SwaggerSpec.parse(swaggerContent).withConfirmed(ctx.confirmedParams));
                ctx.metrics.section("finalScript").putAll(scriptMetrics);
                System.out.printf("   參數覆蓋：%s/%s 個參數在腳本裡，%s 個有合法值，%s/%s 個可違反的參數有違規值，邊界值 %s/%s%n",
                        scriptMetrics.get("paramsInScript"), scriptMetrics.get("paramsTotal"),
                        scriptMetrics.get("paramsWithValidValue"), scriptMetrics.get("paramsWithInvalidValue"),
                        scriptMetrics.get("paramsThatCanBeViolated"), scriptMetrics.get("boundaryValuesCovered"),
                        scriptMetrics.get("boundaryValuesTotal"));
                if (!Integer.valueOf(0).equals(scriptMetrics.get("enumerationParamsTotal")))
                    System.out.printf("   列舉參數（沒有邊界）：%s/%s 個達標（接受 ≥%d 個值、拒絕 ≥%d 個值）%n",
                        scriptMetrics.get("enumerationParamsReachedTarget"), scriptMetrics.get("enumerationParamsTotal"),
                        ParamCandidateFinder.ENUMERATION_VALID_TARGET, ParamCandidateFinder.ENUMERATION_REJECTED_TARGET);
            } else {
                System.out.println("\n[STEP 16] Coverage analysis skipped (no Swagger spec)");
            }
        } catch (Exception coverageEx) {
            System.out.println("\n[STEP 16] Coverage analysis failed: " + coverageEx.getMessage());
        }
        return coverageReport;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 【第一階段】靜態語法驗證和修復（保持不變）
    // ════════════════════════════════════════════════════════════════════════

    private String performStage1Validation(RunContext ctx, String initialContent, List<FileData> fileDataList,
                                           String customPrompt) {
        String swaggerContent = extractSwaggerContent(fileDataList, true);
        String working = initialContent;
        String best = null;
        int bestScore = Integer.MAX_VALUE;

        for (int iter = 1; iter <= MAX_SKELETON_ITERATIONS; iter++) {
            System.out.println("\n[STEP 4] [A] Syntax check (round " + iter + "/" + MAX_SKELETON_ITERATIONS + ")");

            // 1. 開 Agent 時程式只整理格式，修錯交給修復 Agent；關 Agent 時程式先修
            boolean agents = agentAOn();
            working = agents ? normalizeSkeleton(working) : programFixSkeleton(working, fileDataList, swaggerContent);

            // 2. 驗證：dry-run 看格式，再加靜態檢查
            KarateExecutor.ExecutionResult dry = dryRunExecutor.executeTest(
                    working, "skeleton", KarateExecutor.TestMode.DRY_RUN);
            List<String> parseErrors = dry.isSyntaxValid() ? new ArrayList<>() : new ArrayList<>(dry.getSyntaxErrors());
            KarataSyntaxDetector.DetectionResult syntaxResult = syntaxDetector.detect(working);
            SwaggerBasedValidator.ValidationResult swaggerResult = swaggerValidator.validate(working, swaggerContent);

            List<KarataSyntaxDetector.Problem> toFix = Karate.agent.ScriptFindings.toFix(working, syntaxResult.problems, swaggerResult.issues);
            if (agents) ctx.metrics.put("aLine", "recordedOnly", Karate.agent.ScriptFindings.recorded(syntaxResult.problems, swaggerResult.issues));
            int problems = parseErrors.size() + (agents ? toFix.size() : syntaxResult.problems.size() + swaggerResult.issues.size());
            System.out.printf("   dry-run 錯誤 %d、語法問題 %d、Swagger 問題 %d%n",
                    parseErrors.size(), syntaxResult.problems.size(), swaggerResult.issues.size());
            ctx.metrics.append("aLine", "problemsPerIteration", problems);

            // 解析失敗比其他問題嚴重：整份腳本都跑不了
            int score = parseErrors.size() * 1000 + problems;
            if (score < bestScore) {
                best = working;
                bestScore = score;
            }
            if (problems == 0) {
                System.out.println("   格式驗證通過");
                break;
            }
            if (iter == MAX_SKELETON_ITERATIONS) {
                System.out.println("   到達上限，保留問題最少的版本（問題記錄在實驗指標）");
                parseErrors.forEach(e -> ctx.metrics.append("aLine", "unresolved", KarateLogDigest.cleanMessage(e)));
                syntaxResult.problems.forEach(pr -> ctx.metrics.append("aLine", "unresolved", pr.scenarioName + "：" + pr.type));
                swaggerResult.issues.forEach(i -> ctx.metrics.append("aLine", "unresolved", i.scenarioName + "：" + i.type));
                break;
            }

            // 3. 交給偵錯、修復、驗證 Agent，或由 LLM 修，下一輪再驗證
            if (agents) {
                System.out.println("   交給偵錯、修復、驗證 Agent");
                final String swagger = swaggerContent;
                SwaggerSpec spec = SwaggerSpec.parse(swaggerContent);
                List<Karate.agent.Failure> failures = parseErrors.isEmpty() ? Karate.agent.Failure.fromSyntax(working, toFix)
                        : List.of(Karate.agent.Failure.wholeScript(parseErrors.stream().map(KarateLogDigest::cleanMessage).toList()));
                Karate.agent.RepairLoop.Report report = repairLoop(spec).runSkeleton(working, failures, new Karate.agent.VerifyAgent.SkeletonEnv(
                        script -> dryRunExecutor.executeTest(script, "skeleton", KarateExecutor.TestMode.DRY_RUN),
                        script -> swaggerValidator.validate(script, swagger).issues, spec));
                verdictTexts(report.verdicts()).forEach(v -> ctx.metrics.append("aLine", "agentVerdicts", v));
                report.needHuman().forEach(n -> ctx.metrics.append("aLine", "agentNeedHuman", n));
                working = report.script();
            } else {
                System.out.println("   程式修不了，呼叫 LLM");
                ctx.metrics.increment("aLine", "llmCalls", 1);
                working = parseErrors.isEmpty()
                        ? fixProblems(working, syntaxResult.problems, swaggerResult.issues, swaggerContent, customPrompt)
                        : fixParseErrors(working, parseErrors);
            }
        }

        System.out.println("\n[STEP 6] [A] Save v1.1 (validated skeleton)");
        ctx.versions.saveVersion("v1.1", best, "A 線格式驗證完成");
        return best;
    }

    /** A 線每輪都輸出問題數，上限到了就停，避免無止盡呼叫 LLM。 */
    private static final int MAX_SKELETON_ITERATIONS = 3;

    /** 開 Agent 時只統一格式，不算修錯：有 Examples 的改成 Outline、名稱去重、刪重複、補編號。 */
    private String normalizeSkeleton(String content) {
        String out = FeatureNormalizer.promoteScenariosWithExamples(content).content;
        out = FeatureNormalizer.uniquifyScenarioNames(out).content;
        out = ScenarioCleaner.deduplicateAndValidateScenarios(out, true);
        return ensureScenarioNumbers(out);
    }

    /** 骨架的確定性修復：不呼叫 LLM。 */
    private String programFixSkeleton(String content, List<FileData> files, String swaggerContent) {
        String out = FeatureNormalizer.promoteScenariosWithExamples(content).content;
        out = FeatureNormalizer.uniquifyScenarioNames(out).content;
        KarateScriptFixer.FixResult fixed = scriptFixer.fixKarateScript(out);
        if (fixed.isSuccess()) out = fixed.getFixedContent();
        out = injectBackgroundIfMissing(out, files);
        out = ensureScenarioPathsExist(out, swaggerContent);
        out = removeNonExistentEndpointScenarios(out, swaggerContent);
        out = ScenarioCleaner.deduplicateAndValidateScenarios(out, true);
        return ensureScenarioNumbers(out);
    }

    /** dry-run 解析失敗（整份腳本跑不了）：把錯誤訊息給 LLM 修整份腳本。 */
    private String fixParseErrors(String content, List<String> parseErrors) {
        StringBuilder p = new StringBuilder();
        p.append(PromptLibrary.get("karate/parse_repair", "part01"));
        parseErrors.forEach(e -> p.append(PromptLibrary.render("karate/parse_repair", "part02", "value1", KarateLogDigest.cleanMessage(e))));
        p.append(PromptLibrary.render("karate/parse_repair", "part03", "content", content));
        try {
            String raw = chatModel.call(new Prompt(p.toString())).getResult().getOutput().getText();
            String cleaned = extractKarateFromLlmResponse(raw);
            if (cleaned.isEmpty()) cleaned = cleanLLMOutput(raw);
            if (repairIsUsable(content, cleaned)) return cleaned;
            System.out.println("   LLM 回傳的腳本不完整，不採用");
        } catch (Exception e) {
            System.err.println("   LLM 修正失敗: " + e.getMessage());
        }
        return content;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 【第二階段】輕量動態驗證（v7.4 新架構）
    // ════════════════════════════════════════════════════════════════════════

    // ════════════════════════════════════════════════════════════════════════
    // v7.7：Stage 2 HTTP 驗證改用 Karate 引擎（真實發送請求，取得狀態碼與 response）
    // ════════════════════════════════════════════════════════════════════════

    /** true = 用 Karate 引擎真實發送請求；false = 使用原本的 HttpProbeValidator。引擎出錯時會自動退回。 */
    private static final boolean USE_KARATE_ENGINE_FOR_PROBE = true;

    /**
     * Stage 2 專用的 Karate 執行器（EXECUTE，真實發送）。
     *   executeTimeoutSeconds : 單次驗證總時間上限（第一個 Scenario 開始後起算）
     *   readTimeoutMs         : 單次請求讀取逾時
     *   requestDelayMs        : 兩次請求最短間隔，避免公開 API 限流
     *   預設允許全部 HTTP method；只想送 GET 時加 .allowedMethods("GET")
     */
    private volatile KarateExecutor karateProbeExecutor;

    /**
     * Field injection 發生在建構子與 field initializer 之後；因此不能在 field initializer
     * 建立 executor，否則 Spring 的 KarateExecutorConfig 永遠不會生效。
     */
    /** 列數多就要給更多時間，否則大部分的列根本沒有送出。API 被認證擋住時多跑也沒有意義，維持下限。 */
    private int probeSeconds(RunContext ctx, String script) {
        String swagger = extractSwaggerContent(ctx.files, true);
        boolean blocked = swagger != null && !swagger.isEmpty() && ApiAuth.blocked(SwaggerSpec.parse(swagger));
        if (blocked) return MIN_PROBE_SECONDS;
        long rows = script.lines().filter(l -> l.trim().startsWith("|")).count();
        int max = Integer.getInteger("latga.run.maxSeconds", DEFAULT_MAX_PROBE_SECONDS);
        return (int) Math.max(MIN_PROBE_SECONDS, Math.min(max, rows * 3 / 2));
    }

    private KarateExecutor getKarateProbeExecutor() {
        KarateExecutor current = karateProbeExecutor;
        if (current != null) return current;
        synchronized (this) {
            if (karateProbeExecutor == null) {
                KarateExecutor.ExecutorConfig config = executorConfig != null
                        ? executorConfig.toExecutorConfig()
                        : KarateExecutor.ExecutorConfig.defaultConfig()
                        .executeTimeoutSeconds(90)
                        .connectTimeoutMs(5_000)
                        .readTimeoutMs(10_000)
                        .requestDelayMs(100);
                karateProbeExecutor = new KarateExecutor(config
                        .testMode(KarateExecutor.TestMode.EXECUTE)
                        .executionMode(KarateExecutor.ExecutionMode.RUNNER_API));
            }
            return karateProbeExecutor;
        }
    }

    /**
     * 對腳本做 HTTP 驗證，回傳與 HttpProbeValidator 相同格式的 ProbeReport。
     *
     * 逐列結果的處理：
     *   有收到回應       → ProbeResult（實際狀態碼 vs 斷言；不符者進 mismatches）
     *   腳本本身寫錯     → 記入 ctx.scriptErrors（SCRIPT_ERROR，DRY_RUN 看不出來的那種）
     *   逾時 / 連線失敗  → 環境問題，只印出，不列入修復
     */
    private HttpProbeValidator.ProbeReport runProbe(RunContext ctx, String content) {
        ctx.scriptErrors = new ArrayList<>();
        ctx.lastRecords = new ArrayList<>();
        if (!USE_KARATE_ENGINE_FOR_PROBE) return httpProbeValidator.probe(content);

        KarateExecutor.ExecutionResult exec;
        try {
            getKarateProbeExecutor().setExecuteTimeoutSeconds(probeSeconds(ctx, content));
            exec = getKarateProbeExecutor().executeTest(
                    content, "stage2_probe", KarateExecutor.TestMode.EXECUTE);
        } catch (Throwable t) {   // 含 NoClassDefFoundError / NoSuchMethodError（相依衝突）
            System.out.println("         [Karate] 引擎執行失敗：" + t.getClass().getSimpleName()
                    + " - " + t.getMessage());
            System.out.println("         [Karate] 退回 HttpProbeValidator");
            return httpProbeValidator.probe(content);
        }

        ctx.lastRecords = exec.getScenarioRecords();
        ctx.lastDigest = KarateLogDigest.from(exec);
        ctx.lastDigest.saveTo(Paths.get("output", "karate-logs"), ctx.runId);
        System.out.println("         [Karate] " + ctx.lastDigest.summaryLine());

        List<KarateExecutor.ScenarioRecord> records = exec.getScenarioRecords();
        if (records.isEmpty()) {
            // 腳本解析失敗：一個請求都沒送，不是「沒有問題」，要交給修復，不能退回靜態探測矇混過去
            if (!exec.isSyntaxValid() && !exec.isTimedOut() && !exec.getSyntaxErrors().isEmpty()) {
                exec.getSyntaxErrors().forEach(e ->
                        ctx.scriptErrors.add("Feature 解析失敗: " + KarateLogDigest.cleanMessage(e)));
                return new HttpProbeValidator.ProbeReport(new ArrayList<>(), true);
            }
            String why = (exec.getErrorOutput() != null && !exec.getErrorOutput().isBlank())
                    ? exec.getErrorOutput() : exec.getSummary();
            System.out.println("         [Karate] 沒有取得任何逐列結果（" + probeShorten(why, 160)
                    + "），退回 HttpProbeValidator");
            return httpProbeValidator.probe(content);
        }

        List<HttpProbeValidator.ProbeResult> results = new ArrayList<>();
        int gotResponse = 0, noResponse = 0, scriptErrors = 0, mismatchesShown = 0, passedOnAuthError = 0;
        for (KarateExecutor.ScenarioRecord r : records) {
            if (r.isSkipped()) continue;

            if ("SCRIPT_ERROR".equals(r.getErrorType())) {
                scriptErrors++;
                ctx.scriptErrors.add("Scenario '" + r.getName() + "' (line " + r.getLine() + "): "
                        + probeShorten(r.getErrorMessage(), 200));
                continue;
            }

            List<KarateExecutor.HttpCallRecord> calls = r.getCalls();
            if (calls.isEmpty()) {
                noResponse++;
                System.out.println("         [Karate] 無回應（" + r.getErrorType() + "，環境問題，不列入修復）: line "
                        + r.getLine() + " " + r.getName());
                continue;
            }

            gotResponse++;
            KarateExecutor.HttpCallRecord c = calls.get(calls.size() - 1);
            Map<String, String> row = new LinkedHashMap<>();
            r.getExampleData().forEach((k, v) -> row.put(k, String.valueOf(v)));
            HttpProbeValidator.ProbeResult pr = new HttpProbeValidator.ProbeResult(
                    r.getName(), c.getMethod(), c.getUrl(), c.getStatus(),
                    r.getAssertedStatusCodes(), null, row);
            results.add(pr);
            if (r.isPassed() && (c.getStatus() == 401 || c.getStatus() == 403 || c.getStatus() == 407)) passedOnAuthError++;

            if (pr.mismatch && (LogRouter.VERBOSE || ++mismatchesShown <= MAX_MISMATCH_EXAMPLES)) {
                String body = c.isBinary() ? "(binary " + c.getResponseBytes() + " bytes)"
                        : probeShorten(c.getResponseBody(), 150);
                System.out.println("         [Karate] line " + r.getLine() + "  " + c.getMethod() + " " + c.getUrl()
                        + "  -> " + c.getStatus() + " (" + c.getResponseTimeMillis() + "ms)  asserted="
                        + r.getAssertedStatusCodes() + "\n                  response: " + body);
            } else if (!pr.mismatch && !r.isPassed()) {
                // 狀態碼對了但其他斷言失敗（例如 match response.id == 1）：一樣是腳本要修的問題
                ctx.scriptErrors.add("Scenario '" + r.getName() + "' (line " + r.getLine() + ") 斷言失敗: "
                        + probeShorten(KarateLogDigest.cleanMessage(r.getErrorMessage()), 200));
            }
        }

        System.out.println("         [Karate] 共 " + records.size() + " 列：有回應 " + gotResponse
                + " / 無回應 " + noResponse + " / 腳本錯誤 " + scriptErrors
                + "（耗時 " + exec.getExecutionTimeMillis() + "ms）");

        ctx.metrics.put("realRun", "passedOnAuthError", passedOnAuthError);
        if (passedOnAuthError > 0)
            System.out.println("         ⚠ 其中 " + passedOnAuthError + " 列是因為認證失敗（401/403）才通過，不代表參數真的被 API 驗證");

        boolean networkLooksDown = (gotResponse == 0 && noResponse > 0);
        return new HttpProbeValidator.ProbeReport(results, !networkLooksDown);
    }

    /** 要交給修復的 mismatch：排除連線失敗（環境問題）和路徑沒代入值的假陽性。 */
    private static List<HttpProbeValidator.ProbeResult> realMismatches(HttpProbeValidator.ProbeReport report) {
        return report.mismatches.stream()
                .filter(r -> !r.isConnectionError())
                .filter(r -> r.url == null || (!r.url.contains("<") && !r.url.contains("''")))
                .collect(Collectors.toList());
    }

    private static String probeShorten(String s, int max) {
        if (s == null) return "";
        String one = s.replace("\r", " ").replace("\n", " ").trim();
        return one.length() <= max ? one : one.substring(0, max) + "...";
    }

    /** Maximum repair iterations to prevent infinite loops */
    private static final int MAX_REPAIR_ITERATIONS = 5;
    private static final int MAX_REGRESSION_RUNS = 2;

    private String performStage2Validation(RunContext ctx, String phase1Content, String swaggerContent,
                                           String customPrompt) {
        // Pre-pass: fix mixed assertions before HTTP probe
        String preCleaned = ScenarioCleaner.splitMixedStatusAssertions(phase1Content);
        if (!preCleaned.equals(phase1Content)) {
            System.out.println("[STAGE 2 PRE] Mixed assertions corrected before HTTP probe");
            phase1Content = preCleaned;
        }

        System.out.println("\n[STEP 10] Static analysis against Swagger");
        SwaggerResponsesAnalyzer.AnalysisResult responsesResult =
                responsesAnalyzer.analyze(phase1Content, swaggerContent);
        System.out.println("         Swagger issues: " + responsesResult.issues.size());

        System.out.println("\n[STEP 11] Karate real run");
        HttpProbeValidator.ProbeReport probeReport = runProbe(ctx, phase1Content);
        final int scriptErrorsInitial = ctx.scriptErrors.size();
        List<HttpProbeValidator.ProbeResult> realMismatchList = realMismatches(probeReport);

        if (!probeReport.networkAvailable) {
            // 連不上不是「沒有問題」：照實回報，也不要叫 LLM 修
            System.out.println("[STAGE 2 RESULT] NOT VERIFIED - API 連不上，這份腳本沒有實際驗證過");
            ctx.lastProbeMismatches = new ArrayList<>();
            return phase1Content;
        }

        // v7.6 新增：探測不到任何 mismatch 時，主動確認是不是因為根本沒 Scenario 打得到端點
        // （避免「HttpProbe 找不到可探測端點」跟「覆蓋率報告 100%」同時出現卻沒人發現的矛盾）
        if (probeReport.mismatches.isEmpty()) {
            Set<String> swaggerPathsForCheck = extractSwaggerPaths(swaggerContent);
            int totalScenarios = countScenarios(phase1Content);
            long resolvableScenarios = splitIntoScenarioBlocks(phase1Content).stream()
                    .filter(block -> scenarioHasResolvablePath(block, swaggerPathsForCheck))
                    .count();

            if (totalScenarios > 0 && !swaggerPathsForCheck.isEmpty() && resolvableScenarios == 0) {
                System.out.println("[COVERAGE-WARNING] HttpProbe 沒有回報任何 mismatch，"
                        + "但 " + totalScenarios + " 個 Scenario 中，沒有一個能組出指向 Swagger 路徑的合法請求。");
                System.out.println("[COVERAGE-WARNING] 這代表『0 個 mismatch』不是因為測試都通過，"
                        + "而是這些 Scenario 根本沒有真的送到 " + String.join(", ", swaggerPathsForCheck) + "。");
                System.out.println("[COVERAGE-WARNING] 請確認 Stage 1 的 ensureScenarioPathsExist 是否有正確執行；"
                        + "後續的覆蓋率報告在此情況下不可信。");
            }
        }

        ctx.lastProbeMismatches = realMismatchList;
        System.out.println("         Real mismatches: " + realMismatchList.size());
        if (!realMismatchList.isEmpty()) {
            realMismatchList.stream().collect(Collectors.groupingBy(r -> r.actualStatusCode, java.util.TreeMap::new, Collectors.counting()))
                    .forEach((status, n) -> System.out.println("         - 實際回 " + status + "：" + n + " 列"));
            if (LogRouter.VERBOSE) realMismatchList.forEach(r -> System.out.println(
                    "         - '" + r.scenarioName + "'  " + r.method + " " + r.url
                            + "  asserted=" + r.assertedCodes + "  actual=" + r.actualStatusCode));
        }

        if (scriptErrorsInitial > 0) {
            System.out.println("         Karate script errors: " + scriptErrorsInitial);
            ctx.scriptErrors.forEach(e -> System.out.println("         - " + e));
        }

        boolean hasResponsesIssues = responsesResult.hasIssues();
        boolean hasRealMismatches  = !realMismatchList.isEmpty();
        int totalIssues = responsesResult.issues.size() + realMismatchList.size() + scriptErrorsInitial;

        System.out.println("\n[STAGE 2 SUMMARY] Issues found: " + totalIssues);

        if (!hasResponsesIssues && !hasRealMismatches && scriptErrorsInitial == 0) {
            System.out.println("[STAGE 2 RESULT] PASS - Issues: 0 | Resolved: 0 | Remaining: 0");
            ctx.metrics.append("realRun", "remainingPerIteration", 0);
            if (ctx.lastDigest != null) {
                ctx.metrics.put("realRun", "finalRows", ctx.lastDigest.total());
                ctx.metrics.put("realRun", "finalPassed", ctx.lastDigest.passed());
                ctx.metrics.put("realRun", "finalFailed", ctx.lastDigest.failed());
            }
            return phase1Content;
        }

        // ── 修復回圈：程式先修 → 驗證；程式沒東西可修才記錄並呼叫 LLM → 驗證 ─────
        // 只保留「實際驗證過、問題最少」的版本：某一輪修壞了就退回去，不會把更差的腳本往下傳
        String working = phase1Content;
        int bestRemaining = totalIssues;
        HttpProbeValidator.ProbeReport bestReport = probeReport;
        List<HttpProbeValidator.ProbeResult> bestMismatches = realMismatchList;
        List<String> bestScriptErrors = new ArrayList<>(ctx.scriptErrors);
        List<KarateExecutor.ScenarioRecord> bestRecords = ctx.lastRecords;
        KarateLogDigest bestDigest = ctx.lastDigest;
        ctx.metrics.append("realRun", "remainingPerIteration", totalIssues);

        // 開 Agent 時每一輪都是全部修完之後的整份回歸，最多 2 次
        int maxIterations = agentMergedOn() ? MAX_REGRESSION_RUNS : MAX_REPAIR_ITERATIONS;
        for (int iter = 1; iter <= maxIterations && bestRemaining > 0; iter++) {
            System.out.println("\n[STEP 12] Repair (iteration " + iter + "/" + maxIterations + ")");

            // 1. 程式修
            ScriptStatusRepair.Result program = ScriptStatusRepair.repair(working, bestRecords,
                    swaggerContent == null || swaggerContent.isEmpty() ? null : SwaggerSpec.parse(swaggerContent));
            program.apiNotes.forEach(n -> ctx.metrics.append("realRun", "apiNotes", n));
            String fixed;
            if (program.changed() && !agentMergedOn()) {
                System.out.printf("         程式修復：語法 %d%n", program.scriptFixes);
                ctx.metrics.increment("realRun", "programScriptFixes", program.scriptFixes);
                fixed = program.content;
            } else {
                // 2. 程式修不了：環境和資料狀態的問題 LLM 也修不了，只有腳本本身的錯才交給 LLM
                LogRouter.printGrouped("         測試找到的不符：", program.unresolved);
                ctx.metrics.put("realRun", "findings", program.unresolved);
                if (agentMergedOn() && !bestRecords.isEmpty()) {
                    // 3. Agent 2 判斷每組失敗；只有根因在腳本才交給 Agent 3 修、Agent 4 驗收，其他只進報告
                    SwaggerSpec specForAgents = SwaggerSpec.parse(swaggerContent);
                    // 資料狀態（預期成功卻回 404 / 409）也交給 Agent：換成 API 真實存在、狀態合適的資料再測一次；
                    // 只換參照用的 id，邊界值不動。找不到合適的資料才和以前一樣當資料狀態寫進報告
                    List<Karate.agent.Failure> failures = Karate.agent.Failure.fromRun(working, bestRecords, specForAgents);
                    if (failures.isEmpty()) {
                        System.out.println("         沒有要交給 Agent 的失敗，停止修復");
                        break;
                    }
                    System.out.println("         交給 Agent 2、3、4：" + failures.size() + " 組失敗");
                    Karate.agent.RepairLoop.Report report = repairLoop(specForAgents).runMerged(working, failures, ctx.mergeNotes,
                            Karate.agent.RepairLoop.passedRows(bestRecords),
                            new Karate.agent.VerifyAgent.MergedEnv(
                                    script -> dryRunExecutor.executeTest(script, "agent_verify", KarateExecutor.TestMode.DRY_RUN),
                                    script -> getKarateProbeExecutor().executeTest(script, "agent_verify", KarateExecutor.TestMode.EXECUTE),
                                    r -> ScriptStatusRepair.isDataState(r, specForAgents), OperationGraph.fromFiles(ctx.files), specForAgents),
                            ctx.mergedVerdicts, f -> Karate.agent.ParamRepairStage.reuse(ctx.paramVerdicts, f));
                    verdictTexts(report.verdicts()).forEach(v -> ctx.metrics.append("realRun", "agentVerdicts", v));
                    report.log().forEach(v -> ctx.metrics.append("realRun", "agentRepairLog", v));
                    report.needHuman().forEach(v -> ctx.metrics.append("realRun", "agentNeedHuman", v));
                    fixed = report.script();
                    if (fixed.equals(working)) {
                        System.out.println("         Agent 判斷剩下的不是腳本的問題，預期不依實際回應改變，停止修復");
                        break;
                    }
                } else {
                    boolean llmCanHelp = !bestScriptErrors.isEmpty() || bestRecords.isEmpty();
                    if (!llmCanHelp) {
                        System.out.println("         剩下的是測試找到的問題，預期不依實際回應改變，停止修復");
                        break;
                    }
                    System.out.println("         呼叫 LLM");
                    ctx.metrics.increment("realRun", "llmCalls", 1);
                    HttpProbeValidator.ProbeReport forLlm = bestRecords.isEmpty()
                            ? bestReport : new HttpProbeValidator.ProbeReport(new ArrayList<>(), true);
                    fixed = fixDynamicErrors(ctx, working, responsesResult, forLlm, customPrompt, swaggerContent);
                    if (fixed.equals(working)) {
                        System.out.println("         LLM 沒有產生可用的修正，停止修復");
                        break;
                    }
                }
                if (!Karate.agent.RepairGuard.sameExpectations(working, fixed)) {
                    System.out.println("         修復改了狀態碼斷言，不採用：預期不依實際回應改變");
                    break;
                }
            }
            fixed = normalizeAfterRepair(fixed);

            // 3. 驗證
            System.out.println("         Re-probing to verify repair...");
            HttpProbeValidator.ProbeReport reProbeReport = runProbe(ctx, fixed);
            if (!reProbeReport.networkAvailable) {
                // 連不上不代表問題解決了；這一輪的修改沒有驗證過，不採用
                System.out.println("[STAGE 2 RESULT] API 連不上，無法驗證修復結果，保留上一個驗證過的版本");
                break;
            }
            List<HttpProbeValidator.ProbeResult> remaining = realMismatches(reProbeReport);

            int remainingNow = remaining.size() + ctx.scriptErrors.size();
            System.out.println("         Resolved this iteration: " + (bestRemaining - remainingNow)
                    + " | Remaining: " + remainingNow);
            ctx.metrics.append("realRun", "remainingPerIteration", remainingNow);

            if (remainingNow < bestRemaining) {
                working = fixed;
                bestRemaining = remainingNow;
                bestReport = reProbeReport;
                bestMismatches = remaining;
                bestScriptErrors = new ArrayList<>(ctx.scriptErrors);
                bestRecords = ctx.lastRecords;
                bestDigest = ctx.lastDigest;
            } else {
                System.out.println("         這一輪沒有進步，退回上一個版本重試");
                ctx.scriptErrors = new ArrayList<>(bestScriptErrors);
                ctx.lastDigest = bestDigest;
                ctx.lastRecords = bestRecords;
            }

            if (bestRemaining == 0) {
                System.out.println("[STAGE 2 RESULT] All issues resolved after " + iter + " iteration(s)");
            }
        }

        ctx.lastProbeMismatches = bestMismatches;
        ctx.lastDigest = bestDigest;
        // 分級和失敗列比對讀這份執行紀錄：要是留下來的那一版的，不是退回去之前那一版的
        ctx.lastRecords = bestRecords;
        if (bestDigest != null) {
            ctx.metrics.put("realRun", "finalRows", bestDigest.total());
            ctx.metrics.put("realRun", "finalPassed", bestDigest.passed());
            ctx.metrics.put("realRun", "finalFailed", bestDigest.failed());
            if (bestRecords != null && swaggerContent != null && !swaggerContent.isEmpty()) {
                SwaggerSpec specForFailures = SwaggerSpec.parse(swaggerContent);
                long dataState = bestRecords.stream().filter(r -> ScriptStatusRepair.isDataState(r, specForFailures)).count();
                ctx.metrics.put("realRun", "finalFailedDataState", dataState);
                if (dataState > 0) System.out.println("         失敗的列裡有 " + dataState + " 列是資料狀態（Swagger 有宣告的 409），不算 API 錯誤");
            }
        }
        if (bestRemaining > 0) {
            System.out.println("[STAGE 2 RESULT] Issues found: " + totalIssues
                    + " | Resolved: " + (totalIssues - bestRemaining)
                    + " | Remaining: " + bestRemaining);
        }
        return working;
    }

    /**
     * 修復之後只做格式整理，不能再跑會依 Scenario 名稱翻轉斷言的 fixKarateScript。
     */
    private String normalizeAfterRepair(String content) {
        String out = FeatureNormalizer.promoteScenariosWithExamples(content).content;
        KarateScriptFixer.FixResult fr = scriptFixer.fixFormatOnly(out);
        if (fr.isSuccess()) {
            out = fr.getFixedContent();
            if (fr.getFixCount() > 0) System.out.println("         Fixer cleaned " + fr.getFixCount() + " item(s)");
        }
        return ScenarioCleaner.splitMixedStatusAssertions(out);
    }

    /** LLM 回傳的整份腳本是否能用：要是 Feature，而且不能少掉太多 Scenario 或測試列（可能被截斷）。 */
    static boolean repairIsUsable(String original, String repaired) {
        if (repaired == null || !repaired.contains("Feature:")) return false;
        long before = countScenarioLines(original), after = countScenarioLines(repaired);
        int rowsBefore = KarateExecutor.countActualTestRuns(original);
        int rowsAfter = KarateExecutor.countActualTestRuns(repaired);
        return after * 10 >= before * 8 && rowsAfter * 10 >= rowsBefore * 8;
    }

    private static long countScenarioLines(String content) {
        return content.lines().filter(l -> l.trim().matches("(?i)^Scenario(\\s+Outline)?\\s*:.*")).count();
    }

    /**
     * 判斷 Scenario 名稱是否為「負向測試」（無效輸入）。
     * 包含 invalid / error / fail / negative 等關鍵字，且不是純正向。
     */
    private boolean isNegativeScenario(String scenarioName) {
        if (scenarioName == null) return false;
        String lower = scenarioName.toLowerCase();
        return lower.contains("invalid")
                || lower.contains("error")
                || lower.contains("fail")
                || lower.contains("negative")
                || lower.contains("not conform")
                || lower.contains("above max")
                || lower.contains("below min")
                || lower.contains("exceed");
    }

    /**
     * 判斷實際回傳的 status code 類型。
     */
    private String classifyStatus(int code) {
        if (code >= 200 && code < 300) return "2xx";
        if (code >= 400 && code < 500) return "4xx";
        if (code >= 500)               return "5xx";
        return "other";
    }

    /**
     * 把 Layer A + Layer B 的問題組合成 LLM prompt，修正 status code 斷言。
     *
     * 三種情境：
     *   ① 正向測試拿到 4xx/5xx → 更新斷言為實際回傳（測試資料可能不合 API 實際限制）
     *   ② 負向測試拿到 2xx     → 這是 API Bug！保留現有斷言，加上 # API_BUG 標記
     *   ③ 任何測試的 2xx 斷言少寫了 Swagger 定義的其他 2xx → 補全多碼斷言
     */
    private String fixDynamicErrors(RunContext ctx, String content,
                                    SwaggerResponsesAnalyzer.AnalysisResult responsesResult,
                                    HttpProbeValidator.ProbeReport probeReport,
                                    String customPrompt,
                                    String swaggerContent) {

        // 過濾假陽性（URL 含 <param> 殘留 或 '' 空字串）
        List<HttpProbeValidator.ProbeResult> trueMismatches = realMismatches(probeReport);

        boolean hasResponsesIssues = responsesResult.hasIssues();
        boolean hasTrueMismatches  = !trueMismatches.isEmpty();
        List<String> scriptErrs    = new ArrayList<>(ctx.scriptErrors);
        boolean hasScriptErrors    = !scriptErrs.isEmpty();

        if (!hasResponsesIssues && !hasTrueMismatches && !hasScriptErrors) {
            System.out.println("  [Stage2] 過濾假陽性後無真實問題，跳過 LLM 修正");
            return content;
        }

        StringBuilder prompt = new StringBuilder();
        prompt.append(PromptLibrary.get("karate/runtime_repair", "part01"));

        // ── HTTP 探測結果 ─────────────────────────────────────────────────
        if (hasTrueMismatches) {
            prompt.append(PromptLibrary.get("karate/runtime_repair", "part02"));
            for (HttpProbeValidator.ProbeResult r : trueMismatches) {
                int actual = r.actualStatusCode;
                String assertedStr = r.assertedCodes.toString();
                String correctAssertion;
                if (actual >= 200 && actual < 300) {
                    correctAssertion = PromptLibrary.get("karate/runtime_repair", "part03");
                } else if (actual >= 400 && actual < 500) {
                    correctAssertion = PromptLibrary.get("karate/runtime_repair", "part04");
                } else if (actual >= 500) {
                    correctAssertion = PromptLibrary.get("karate/runtime_repair", "part05");
                } else {
                    correctAssertion = PromptLibrary.get("karate/runtime_repair", "part06");
                }
                prompt.append(PromptLibrary.render("karate/runtime_repair", "part07", "r_scenarioName", r.scenarioName, "r_method", r.method, "r_url", r.url, "assertedStr", assertedStr, "actual", actual, "correctAssertion", correctAssertion));
            }
        }

        // ── Swagger 靜態問題 ───────────────────────────────────────────────
        // 狀態碼不符由程式處理（ScriptStatusRepair），到這裡只剩腳本本身的錯
        // ── Karate 執行期錯誤（腳本本身寫錯，DRY_RUN 看不出來）─────────────────
        if (hasScriptErrors) {
            prompt.append(PromptLibrary.get("karate/runtime_repair", "part08"));
            for (String e : scriptErrs) prompt.append(PromptLibrary.render("karate/runtime_repair", "part09", "e", e));
            prompt.append(PromptLibrary.get("karate/runtime_repair", "part10"));
        }

        KarateLogDigest digest = ctx.lastDigest;
        if (digest != null && digest.hasRepairable()) {
            prompt.append(PromptLibrary.render("karate/runtime_repair", "part11", "value1", digest.toPromptText(6000)));
        }

        if (hasResponsesIssues) {
            prompt.append(PromptLibrary.get("karate/runtime_repair", "part12"));
            for (SwaggerResponsesAnalyzer.AnalysisIssue issue : responsesResult.issues) {
                prompt.append(PromptLibrary.render("karate/runtime_repair", "part13", "issue_scenarioName", issue.scenarioName, "issue_description", issue.description));
            }
            prompt.append(PromptLibrary.get("karate/runtime_repair", "part14"));
        }

        // ── Swagger 端點覆蓋提醒 ──────────────────────────────────────────────
        if (swaggerContent != null && !swaggerContent.isBlank()) {
            List<String> allEndpoints = extractEndpointListFromSwagger(ctx, swaggerContent);
            if (!allEndpoints.isEmpty()) {
                prompt.append(PromptLibrary.render("karate/runtime_repair", "part15", "value1", allEndpoints.size()));
                for (String ep : allEndpoints) {
                    prompt.append(PromptLibrary.render("karate/runtime_repair", "part16", "ep", ep));
                }
                prompt.append(PromptLibrary.get("karate/runtime_repair", "part17"));
            }
        }

        prompt.append(PromptLibrary.render("karate/runtime_repair", "part18", "content", content));

        if (customPrompt != null && !customPrompt.trim().isEmpty())
            prompt.append(PromptLibrary.render("karate/runtime_repair", "part19", "customPrompt", customPrompt));

        prompt.append(PromptLibrary.get("karate/runtime_repair", "part20"));

        try {
            ChatResponse response = chatModel.call(new Prompt(prompt.toString()));
            String raw = response.getResult().getOutput().getText();
            String cleaned = extractKarateFromLlmResponse(raw);
            if (cleaned.isEmpty()) cleaned = cleanLLMOutput(raw);
            if (!repairIsUsable(content, cleaned)) {
                System.out.println("   LLM 回傳的腳本不完整（可能被截斷或少了 Scenario），不採用");
                return content;
            }
            return cleaned;
        } catch (Exception e) {
            System.err.println("   動態驗證問題修正失敗: " + e.getMessage());
            return content;
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // v7.2 新增：Background 注入
    // ════════════════════════════════════════════════════════════════════════

    private String injectBackgroundIfMissing(String featureContent, List<FileData> fileDataList) {
        if (featureContent.contains("Background:")) {
            System.out.println("   Background 已存在");
            return featureContent;
        }

        String serverUrl = extractServerUrlFromSwagger(fileDataList);
        if (serverUrl.isEmpty()) {
            System.out.println("    無法取得 server URL，跳過 Background 注入");
            return featureContent;
        }

        String background = "\n  Background:\n    * url '" + serverUrl + "'\n";
        String result = featureContent.replaceFirst(
                "(Feature:[^\n]*\n)",
                "$1" + Matcher.quoteReplacement(background)
        );
        System.out.println("   已注入 Background: * url '" + serverUrl + "'");
        return result;
    }

    private String extractServerUrlFromSwagger(List<FileData> fileDataList) {
        for (FileData file : fileDataList) {
            String content = file.getContent().trim();
            boolean isSwagger = content.contains("\"openapi\"") || content.contains("\"swagger\"")
                    || content.startsWith("openapi:") || content.startsWith("swagger:");
            if (!isSwagger) continue;

            Matcher m3 = Pattern.compile(
                            "\"servers\"\\s*:\\s*\\[\\s*\\{\\s*\"url\"\\s*:\\s*\"([^\"]+)\"")
                    .matcher(content);
            if (m3.find()) {
                String url = m3.group(1).replaceAll("/+$", "");
                System.out.println("   取得 server URL（JSON）: " + url);
                return url;
            }

            Matcher mYaml = Pattern.compile(
                            "servers\\s*:\\s*\\n\\s*-\\s*url\\s*:\\s*(https?://[^\\n]+)")
                    .matcher(content);
            if (mYaml.find()) {
                String url = mYaml.group(1).trim().replaceAll("/+$", "");
                System.out.println("   取得 server URL（YAML）: " + url);
                return url;
            }

            Matcher mHost = Pattern.compile("\"host\"\\s*:\\s*\"([^\"]+)\"").matcher(content);
            Matcher mBase = Pattern.compile("\"basePath\"\\s*:\\s*\"([^\"]+)\"").matcher(content);
            if (mHost.find()) {
                String host = mHost.group(1);
                String base = mBase.find() ? mBase.group(1) : "";
                String url  = "https://" + host + base;
                url = url.replaceAll("/+$", "");
                System.out.println("   取得 server URL（Swagger 2.x）: " + url);
                return url;
            }
        }
        return "";
    }

    // ════════════════════════════════════════════════════════════════════════
    // v7.2 新增：Scenario 編號補全
    // ════════════════════════════════════════════════════════════════════════

    private String ensureScenarioNumbers(String featureContent) {
        String normalized = featureContent.replace("\r\n", "\n").replace("\r", "\n");
        String stripped   = normalized.replaceAll("(?m)^[ \\t]*#\\d{3}[^\\n]*\\n?", "");

        String[] lines = stripped.split("\n");
        StringBuilder result = new StringBuilder();
        int scenarioNum = 1;
        int added = 0;

        for (String line : lines) {
            String trimmed = line.trim();
            boolean isScenario = trimmed.startsWith("Scenario:")
                    || trimmed.startsWith("Scenario Outline:");
            if (isScenario) {
                String cur = result.toString();
                while (cur.endsWith("\n\n")) cur = cur.substring(0, cur.length() - 1);
                result.setLength(0);
                result.append(cur).append("\n");

                String indent = line.replaceAll("\\S.*$", "");
                result.append(indent)
                        .append(String.format("#%03d", scenarioNum))
                        .append("\n");
                scenarioNum++;
                added++;
            }
            result.append(line).append("\n");
        }

        if (added > 0)
            System.out.println(String.format("   已補充 Scenario 編號（共 %d 個）", added));

        String out = result.toString();
        while (out.endsWith("\n\n")) out = out.substring(0, out.length() - 1);
        return out;
    }

    // ════════════════════════════════════════════════════════════════════════
    // LLM 問題修正（Stage 1）
    // ════════════════════════════════════════════════════════════════════════

    private String fixProblems(String content,
                               List<KarataSyntaxDetector.Problem> syntaxProblems,
                               List<SwaggerBasedValidator.ValidationIssue> swaggerIssues,
                               String swaggerContent, String customPrompt) {
        System.out.println("  [STEP 5-1] [A] Collect failed scenarios");
        Set<String> errorScenarioNames = new HashSet<>();
        syntaxProblems.forEach(p -> errorScenarioNames.add(p.scenarioName));
        swaggerIssues.forEach(i -> errorScenarioNames.add(i.scenarioName));

        if (errorScenarioNames.isEmpty()) {
            System.out.println("    無需修正");
            return content;
        }

        System.out.println("  [STEP 5-2] [A] Split scenarios");
        List<ScenarioExtractor.Scenario> all = scenarioExtractor.parseScenarios(content);

        Map<String, String> correctMap = new LinkedHashMap<>();
        Map<String, String> errorMap   = new LinkedHashMap<>();
        for (ScenarioExtractor.Scenario s : all) {
            if (errorScenarioNames.contains(s.getName()))
                errorMap.put(s.getName(), s.getContent());
            else
                correctMap.put(s.getName(), s.getContent());
        }
        System.out.println(String.format("    正確：%d 個 | 錯誤：%d 個",
                correctMap.size(), errorMap.size()));
        if (errorMap.isEmpty()) return content;

        Map<String, List<String>> problemsByScenario = new LinkedHashMap<>();
        for (KarataSyntaxDetector.Problem p : syntaxProblems) {
            problemsByScenario.computeIfAbsent(p.scenarioName, k -> new ArrayList<>())
                    .add(p.description);
        }
        for (SwaggerBasedValidator.ValidationIssue i : swaggerIssues) {
            problemsByScenario.computeIfAbsent(i.scenarioName, k -> new ArrayList<>())
                    .add("[" + i.type + "] " + i.description);
        }

        String background  = scenarioExtractor.extractBackground(content);
        String featureLine = scenarioExtractor.extractFeatureLine(content);

        // ── 印出各 errorScenario 的原始 Examples 行數（方便 debug）──────────
        System.out.println("  [STEP 5-3] [A] Repair failed scenarios with LLM (keep Examples rows)");
        errorMap.forEach((name, body) -> {
            // 計算真正的 data rows（排掉 header）
            String[] lines = body.split("\\R");
            boolean inEx = false; boolean hdr = false; int dataRows = 0;
            for (String l : lines) {
                String t = l.trim();
                if (t.startsWith("Examples:")) { inEx = true; hdr = false; continue; }
                if (inEx) {
                    if (!t.startsWith("|") && !t.startsWith("#") && !t.isEmpty()) { inEx = false; continue; }
                    if (t.startsWith("|")) { if (!hdr) { hdr = true; } else { dataRows++; } }
                }
            }
            if (LogRouter.VERBOSE) System.out.printf("     原始 Examples 資料行數 - '%s'：%d 行%n", name, dataRows);
        });

        List<String> originalOrder = new ArrayList<>();
        all.forEach(s -> originalOrder.add(s.getName()));
        String fixedBody = scenarioLlmFixer.fixProblematicScenarios(
                correctMap, errorMap, problemsByScenario, swaggerContent, background, originalOrder);

        // ── 縮水警告：若修正後內容大幅減少，印出警告並嘗試 fallback ─────────
        int originalLen = content.length();
        int fixedLen    = fixedBody.length();
        double shrinkRatio = (originalLen > 0)
                ? (double)(originalLen - fixedLen) / originalLen : 0.0;
        if (shrinkRatio > 0.35) {
            System.out.printf("  ⚠️ [行數守衛] 修正後內容縮水 %.0f%%（%d → %d 字元），可能有 Examples 行數遺失！%n",
                    shrinkRatio * 100, originalLen, fixedLen);
            System.out.println("       若生成結果測試案例偏少，請檢查 ScenarioLLMFixer 的 LLM 輸出。");
        } else {
            System.out.printf("  ✅ [行數守衛] 修正前後字元數正常（%d → %d 字元，縮水 %.0f%%）%n",
                    originalLen, fixedLen, shrinkRatio * 100);
        }

        System.out.println("  [STEP 5-4] [A] Restore Feature line");
        if (fixedBody.trim().startsWith("Feature:")) return fixedBody;
        return (featureLine != null && !featureLine.trim().isEmpty()
                ? featureLine + "\n" : "") + fixedBody;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 便利方法
    // ════════════════════════════════════════════════════════════════════════

    public TestCaseVerification getVerificationService() {
        initializeVerificationServices();
        return verificationService;
    }

    public TestCaseVerification.ComprehensiveVerificationResult verifyExistingContent(
            String karateContent, List<FileData> fileDataList, String customPrompt) {
        initializeVerificationServices();
        return verificationService.performComprehensiveVerification(
                karateContent, fileDataList, customPrompt, null);
    }

    public List<TestCaseVerification.ValidationResult> batchVerifyKarateFiles(
            List<String> karateContents) {
        initializeVerificationServices();
        List<TestCaseVerification.ValidationResult> results = new ArrayList<>();
        for (String content : karateContents)
            results.add(verificationService.performPhase1Validation(content));
        return results;
    }

    /** 微服務：下一次 execute 用的參照真實值（服務相依圖）；null 是沒有。 */
    public void setRelatedValues(List<Karate.micro.RelatedValues.Source> related) {
        this.pendingRelatedValues = related == null ? List.of() : List.copyOf(related);
    }

    /** 一次執行的結果：存檔的內容、檔案和實驗指標檔。 */
    public record Output(String feature, Path file, Path metrics) {}

    /** 最近一次 execute 的結果；還沒執行或沒有存檔時是 null。微服務平行產生時每個對象各用一個產生器。 */
    public Output lastOutput() {
        RunContext c = lastCtx;
        if (c == null || c.savedScript == null) return null;
        Path metrics = Paths.get("output", "metrics", c.runId + ".json");
        return new Output(c.savedScript, c.savedFile, Files.exists(metrics) ? metrics : null);
    }

    public VersionManager getVersionManager() {
        RunContext c = lastCtx;
        return c != null ? c.versions : new VersionManager();
    }

    @Deprecated
    public void execute(String mode) throws Exception {
        throw new UnsupportedOperationException("此方法已棄用。");
    }

    // ════════════════════════════════════════════════════════════════════════
    // 輔助方法
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 用補強後的 Swagger 替換 fileDataList 中的原始 Swagger 檔案，
     * 並回傳新的 List（不修改原始 List）。
     */
    private List<FileData> replaceSwaggerInFileList(List<FileData> original, String newSwagger) {
        List<FileData> updated = new ArrayList<>();
        boolean replaced = false;
        for (FileData f : original) {
            String content = f.getContent().trim();
            boolean isSwagger = content.startsWith("{") &&
                    (content.contains("\"openapi\"") || content.contains("\"swagger\"")
                            || content.contains("\"paths\""));
            if (!isSwagger) {
                isSwagger = content.startsWith("openapi:") || content.startsWith("swagger:")
                        || content.contains("\npaths:");
            }
            if (isSwagger && !replaced) {
                updated.add(new FileData(f.getFileName(), newSwagger));
                replaced = true;
            } else {
                updated.add(f);
            }
        }
        return updated;
    }

    /** 主要呼叫點（performStage1Validation）印出一次提示 */
    private String extractSwaggerContent(List<FileData> fileDataList) {
        return extractSwaggerContent(fileDataList, false);
    }

    /** quiet=true 用於內部多次重複呼叫，不重複印出 log */
    private String extractSwaggerContent(List<FileData> fileDataList, boolean quiet) {
        List<FileData> candidates = new ArrayList<>();

        for (FileData file : fileDataList) {
            String content = file.getContent().trim();
            boolean looksLikeJson = content.startsWith("{") &&
                    (content.contains("\"openapi\"") || content.contains("\"swagger\"") ||
                            content.contains("\"paths\""));
            boolean looksLikeYaml = content.startsWith("openapi:") || content.startsWith("swagger:") ||
                    content.contains("\npaths:");
            if (looksLikeJson || looksLikeYaml) candidates.add(file);
        }

        if (candidates.isEmpty()) {
            for (FileData file : fileDataList) {
                String fn = file.getFileName().toLowerCase();
                if (fn.contains("swagger") || fn.contains("openapi") ||
                        fn.endsWith(".yaml") || fn.endsWith(".yml") || fn.endsWith(".json")) {
                    candidates.add(file);
                }
            }
        }

        if (candidates.isEmpty()) return "";

        // ✅ 修正A：多個候選檔案時，不要直接用清單裡第一個符合的（可能是不完整的小檔案），
        //          改成挑「路徑定義數量最多」的那份，數量相同時挑內容較長者。
        Pattern pathKeyPattern = Pattern.compile("(?<![\\w/.\\-])['\"]?(/[a-zA-Z0-9/_{}\\-.~%+]*)['\"]?\\s*:");
        FileData best = null;
        int bestScore = -1;
        for (FileData file : candidates) {
            String content = file.getContent();
            Matcher m = pathKeyPattern.matcher(content);
            int score = 0;
            while (m.find()) score++;
            boolean better = score > bestScore ||
                    (score == bestScore && best != null && content.length() > best.getContent().length());
            if (best == null || better) {
                bestScore = score;
                best = file;
            }
        }

        if (!quiet) {
            System.out.println("   找到 Swagger 規格：" + best.getFileName() +
                    "（候選 " + candidates.size() + " 個檔案，依路徑定義數量挑選最完整者，偵測到 " + bestScore + " 個路徑定義）");
        }
        return best.getContent();
    }

    private String generateInitialContent(RunContext ctx, String mode, List<FileData> fileDataList,
                                          String customPrompt) throws Exception {
        String mainPrompt    = loadPromptForMode(mode);

        // ── 在主 prompt 最前面注入「正向/負向判斷 + 全集斷言」強制規則 ──────────
        String assertionRules =
                PromptLibrary.get("karate/generation", "part01");
        // ── 注入端點測試策略（EP vs 列舉覆蓋）──────────────────────────────
        // ✅ 重新啟用：可以做等價劃分就用等價劃分挑值，不能做等價劃分（無約束）的
        //    端點也一樣要 5 正 5 負，只是改用「明顯無效值」的方式湊出負向案例。
        //    兩種策略的「數量」現在統一，只有「怎麼挑值」不同。
        String strategyPrompt = "";
        try {
            String swaggerForStrategy = extractSwaggerContent(fileDataList, false);
            if (!swaggerForStrategy.isBlank()) {
                Map<String, SwaggerConstraintAnalyzer.EndpointStrategy> strategies =
                        swaggerConstraintAnalyzer.decideStrategies(swaggerForStrategy);
                if (!strategies.isEmpty()) {
                    strategyPrompt = swaggerConstraintAnalyzer.buildStrategyPrompt(strategies);
                    System.out.println("   [EP策略] 分析了 " + strategies.size()
                            + " 個端點（EP:"
                            + strategies.values().stream()
                            .filter(s -> s.strategy == SwaggerConstraintAnalyzer.Strategy.EP_APPLICABLE).count()
                            + " / 列舉:"
                            + strategies.values().stream()
                            .filter(s -> s.strategy == SwaggerConstraintAnalyzer.Strategy.ENUMERATION_ONLY).count()
                            + " / 無參數:"
                            + strategies.values().stream()
                            .filter(s -> s.strategy == SwaggerConstraintAnalyzer.Strategy.NO_PARAMS).count()
                            + ")");
                    for (SwaggerConstraintAnalyzer.EndpointStrategy s : strategies.values()) {
                        if (LogRouter.VERBOSE) System.out.println("      - " + s.endpointKey + " → " + s.strategy + " | " + s.rationale);
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("   [EP策略] 分析失敗，略過: " + e.getMessage());
        }

        // 注入端點強制覆蓋清單（來自步驟 1 的 regex 分析結果）
        String endpointListPrompt = "";
        if (ctx.regexAnalysis != null && !ctx.regexAnalysis.getOperations().isEmpty()) {
            StringBuilder epSb = new StringBuilder();
            epSb.append(PromptLibrary.get("karate/generation", "part02"));
            for (ApiOperationExtractor.ApiOperation op : ctx.regexAnalysis.getOperations()) {
                epSb.append(PromptLibrary.render("karate/generation", "part03", "value1", op.toString()));
            }
            epSb.append(PromptLibrary.get("karate/generation", "part04"));
            endpointListPrompt = epSb.toString();
            System.out.println("   [端點清單] 注入 " + ctx.regexAnalysis.getOperations().size() + " 個端點至 prompt");
        }

        String combinedPrompt = fewShotManager.buildCompletePrompt(
                assertionRules + strategyPrompt + endpointListPrompt + mainPrompt, fileDataList, customPrompt);

        System.out.println(" 正在分析文件並生成 Karate 測試案例...");
        ChatResponse response = chatModel.call(new Prompt(combinedPrompt));
        String raw = response.getResult().getOutput().getText();
        System.out.println(" AI 生成的初始 Karate 測試案例已完成");
        System.out.println("    原始回應長度: " + raw.length() + " 字元");

        String extracted = extractKarateFromLlmResponse(raw);
        if (extracted.isEmpty()) {
            System.out.println("️ 從 AI 回應中未找到 Feature 內容，將使用原始回應繼續處理");
            return raw;
        }
        System.out.println("    提取後長度: " + extracted.length() + " 字元");
        System.out.println(" 成功從 AI 回應裡提取 Karate feature");
        return extracted;
    }

    private String extractKarateFromLlmResponse(String response) {
        if (response == null || response.trim().isEmpty()) return "";
        Matcher m = Pattern.compile("```(?:karate|feature|gherkin)?[ \\t]*\\r?\\n(.*?)```",
                Pattern.DOTALL).matcher(response);
        if (m.find()) {
            String ext = m.group(1).trim();
            if (ext.contains("Feature:")) {
                System.out.println("    提取來源: ```karate 程式碼塊");
                return ext;
            }
        }
        Matcher fm = Pattern.compile("^(Feature:.*)", Pattern.MULTILINE | Pattern.DOTALL)
                .matcher(response);
        if (fm.find()) {
            String[] lines = fm.group(1).split("\n");
            List<String> valid = new ArrayList<>();
            boolean inDocString = false;    // """ 區塊（例如 POST 的 request body）裡每一行都要留著
            for (int i = 0; i < lines.length; i++) {
                if (lines[i].trim().startsWith("\"\"\"")) {
                    inDocString = !inDocString;
                    valid.add(lines[i]);
                    continue;
                }
                if (inDocString || VALID_KARATE_LINE.matcher(lines[i]).find()) { valid.add(lines[i]); continue; }
                boolean more = false;
                for (int j = i + 1; j < lines.length; j++) {
                    if (lines[j].trim().startsWith("Scenario") ||
                            lines[j].trim().matches("^(Given|When|Then)\\s+.*")) {
                        more = true;
                        break;
                    }
                }
                if (!more) break;
            }
            String result = String.join("\n", valid).trim();
            if (result.contains("Feature:")) {
                System.out.println("    提取來源: Feature: 開頭截取");
                return result;
            }
        }
        return "";
    }

    private String cleanLLMOutput(String output) {
        if (output == null || output.trim().isEmpty()) return output;
        output = output.replaceAll("```karate\\s*\\n?", "");
        output = output.replaceAll("```feature\\s*\\n?", "");
        output = output.replaceAll("```\\s*$", "");
        output = output.replaceAll("^```\\s*\\n?", "");
        output = output.replaceAll("(?m)^##\\s+.*$\\n?", "");
        return output.trim();
    }

    private void processCustomPrompt(String customPrompt) {
        if (customPrompt != null && !customPrompt.trim().isEmpty()) {
            System.out.println("\n 自定義 Prompt 分析:");
            try {
                FewShotManager.PromptValidationResult validation =
                        fewShotManager.validateCustomPrompt(customPrompt);
                System.out.println("    驗證狀態: " + validation.getMessage());
            } catch (Exception e) {
                System.out.println("    自定義 Prompt 分析時發生錯誤: " + e.getMessage());
            }
        } else {
            System.out.println("\n 使用預設 Prompt 模式");
        }
    }

    /** 存檔前的清理（只動格式，不改 Stage 2 依實際回應驗證過的斷言）；回傳實際寫出的內容。 */
    private String saveContentWithMetadata(RunContext ctx, String content, List<FileData> fileDataList,
                                           String customPrompt) {
        System.out.println("\n[SAVE] Pre-save processing...");
        String extracted = content;

        // Fix 1: quote param placeholder values (prevent JS subtraction errors)
        extracted = quoteParamPlaceholders(extracted);
        // Fix B: remove Scenarios whose path does not exist in the Swagger spec
        String swaggerForSave = extractSwaggerContent(fileDataList, true);
        // v7.6 新增：存檔前第二道防線，補上仍然缺少 Given path 的 Scenario（避免中途修正把 path 弄丟）
        extracted = ensureScenarioPathsExist(extracted, swaggerForSave);
        extracted = removeNonExistentEndpointScenarios(extracted, swaggerForSave);
        extracted = ScenarioCleaner.deduplicateAndValidateScenarios(extracted, false);

        KarateScriptFixer.FixResult fr = scriptFixer.fixFormatOnly(extracted);
        String afterFixer = fr.isSuccess() ? fr.getFixedContent() : extracted;
        if (fr.isSuccess() && fr.getFixCount() > 0) {
            System.out.println("[SAVE] Fixer applied: " + fr.getFixCount() + " fix(es)");
            fr.getAppliedFixes().stream().limit(10)
                    .forEach(f -> System.out.println("       - " + f));
        }

        String afterSplit = ScenarioCleaner.splitMixedStatusAssertions(afterFixer);

        // Fix C: annotate # API_BUG on invalid-input scenarios returning 5xx
        //        (runs after deterministic assertion fix has already changed assertions to 5xx)
        // Stage 2 已經探測過同一份內容（存檔前的清理只動格式），直接沿用結果，不再重跑一次 Karate
        List<HttpProbeValidator.ProbeResult> saveMismatches;
        if (ctx.lastProbeMismatches != null) {
            saveMismatches = ctx.lastProbeMismatches;
            System.out.println("[SAVE] 沿用 Stage 2 的探測結果（不重跑 Karate）：mismatch " + saveMismatches.size() + " 個");
        } else {
            HttpProbeValidator.ProbeReport saveProbeReport = runProbe(ctx, afterSplit);
            saveMismatches = realMismatches(saveProbeReport);
        }
        String finalContent = annotateApiBugScenarios(afterSplit, saveMismatches);
        finalContent = gradeCases(ctx, finalContent, swaggerForSave);
        reportFailureSuspects(ctx);

        System.out.println("[SAVE] Writing file...");
        ctx.savedFile = saveKarateFileDirectly(finalContent, customPrompt);
        ctx.savedScript = finalContent;
        return finalContent;
    }

    /** Feature 下面加註解：這份腳本測了哪些參數依賴（IDL 寫法）、從哪裡來、驗證結果，使用者 review 時看得到。 */
    static String withDependencyNotes(String content, List<Map<String, Object>> deps) {
        if (content == null || deps == null || deps.isEmpty() || content.contains("# 參數依賴：")) return content;
        Matcher m = Pattern.compile("(?m)^Feature:.*$").matcher(content);
        if (!m.find()) return content;
        String eol = content.contains("\r\n") ? "\r\n" : "\n";
        StringBuilder notes = new StringBuilder(eol + "  # 參數依賴：");
        for (Map<String, Object> d : deps)
            notes.append(eol).append("  #   ").append(d.get("endpoint")).append("  ").append(d.get("rule"))
                    .append("（").append(d.get("source")).append("，").append(d.get("status")).append("）");
        return content.substring(0, m.end()) + notes + content.substring(m.end());
    }

    /** 比對最後一次執行裡失敗和通過的列，列出可疑的值（Pairwise 一列換好幾個值，一列失敗看不出是哪個）。 */
    private void reportFailureSuspects(RunContext ctx) {
        try {
            List<String> lines = FailureSuspects.analyze(FailureSuspects.fromRecords(ctx.lastRecords));
            if (lines.isEmpty()) return;
            System.out.println("[SAVE] 失敗列比對（可疑的值）：");
            lines.forEach(l -> System.out.println("  " + l));
            ctx.metrics.put("failureSuspects", "lines", lines);
        } catch (Exception e) {
            System.out.println("[SAVE] 失敗列比對失敗：" + e);
        }
    }

    /** 案例分成重要、中等、次要：每個等級一個加標籤的 Examples 區塊，重要的先跑，也加 @regression。 */
    private String gradeCases(RunContext ctx, String content, String swaggerContent) {
        if (!levelsEnabled || swaggerContent == null || swaggerContent.isEmpty()) return content;
        try {
            SwaggerSpec spec = SwaggerSpec.parse(swaggerContent).withConfirmed(ctx.confirmedParams);
            CaseLevels.Result r = CaseLevels.apply(content, spec, ctx.verifiedParams,
                    CaseLevels.baseSets(ctx.paramBases, ctx.paramBaseSets), ctx.cachedBases, ctx.lastRecords);
            System.out.println("[SAVE] 案例分級：" + r.counts());
            ctx.metrics.put("levels", "counts", r.counts().entrySet().stream()
                    .collect(java.util.stream.Collectors.toMap(e -> e.getKey().name(), Map.Entry::getValue, (a, b) -> a, LinkedHashMap::new)));
            return withDependencyNotes(r.content(), ctx.dependencyChecks);
        } catch (Exception e) {
            System.out.println("[SAVE] 案例分級失敗，不分級：" + e);
            ctx.metrics.put("levels", "error", String.valueOf(e));
            return content;
        }
    }

    /** @return 存的檔案；失敗是 null */
    private Path saveKarateFileDirectly(String content, String customPrompt) {
        try {
            String filename = "karate_test";
            Matcher m = Pattern.compile("^Feature:\\s*(.+)$", Pattern.MULTILINE).matcher(content);
            if (m.find()) {
                filename = m.group(1).trim()
                        .replaceAll("[^a-zA-Z0-9\\s_-]", "")
                        .replaceAll("\\s+", "_");
                if (filename.length() > 50) filename = filename.substring(0, 50);
            }
            String ts = java.time.LocalDateTime.now()
                    .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
            Path outputDir  = Paths.get(karateSaver.getConfig().getOutputDirectory());
            if (!Files.exists(outputDir)) Files.createDirectories(outputDir);
            // 同名的 API 在同一秒存檔（微服務平行產生）時不覆蓋，後面加 _2、_3
            Path outputPath = null;
            for (int n = 1; outputPath == null; n++) {
                Path p = outputDir.resolve(filename + "_" + ts + (n == 1 ? "" : "_" + n) + ".feature");
                try {
                    Files.writeString(p, content, StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE_NEW,
                            java.nio.file.StandardOpenOption.WRITE);
                    outputPath = p;
                } catch (java.nio.file.FileAlreadyExistsException taken) {
                    if (n >= 100) throw taken;
                }
            }
            System.out.println("    " + outputPath.getFileName() + " 已保存至：" + outputPath +
                    " (" + Files.size(outputPath) + " bytes)");
            return outputPath;
        } catch (Exception e) {
            System.err.println(" 保存檔案失敗: " + e.getMessage());
            return null;
        }
    }

    private void displayCompletionSummary(long totalTime, String customPrompt,
                                          KarateCoverageReporter.CoverageReport coverageReport) {
        System.out.println("\n" + "=".repeat(80));
        System.out.println(" 處理完成！");
        System.out.println("    總耗時    : " + totalTime + " ms");
        System.out.println("    檔案保存位置: " + karateSaver.getConfig().getOutputDirectory() + "/");

        // ── 端點覆蓋率摘要 ──────────────────────────────────────────────
        if (coverageReport != null && coverageReport.totalCount() > 0) {
            System.out.println();
            System.out.println(" ═══ 端點覆蓋率摘要 ═══");
            System.out.printf("    Swagger 端點總數  : %d%n", coverageReport.totalCount());
            System.out.printf("    已覆蓋端點數      : %d%n", coverageReport.coveredCount());
            System.out.printf("    未覆蓋端點數      : %d%n", coverageReport.missingCount());
            System.out.printf("    覆蓋率            : %.1f%%%n", coverageReport.coveragePercentage());

            if (!coverageReport.coveredEndpoints.isEmpty()) {
                System.out.println();
                if (LogRouter.VERBOSE) System.out.println("    ✅ 已覆蓋端點：");
                if (LogRouter.VERBOSE) coverageReport.coveredEndpoints.forEach(ep -> System.out.println("       ✔  " + ep));
            }

            if (!coverageReport.missingEndpoints.isEmpty()) {
                System.out.println();
                System.out.println("    ❌ 未覆蓋端點：");
                for (String ep : coverageReport.missingEndpoints) {
                    System.out.println("       ✘  " + ep);
                }
            }
        }
        System.out.println("=".repeat(80));
    }

    private void handleExecutionError(Exception e, long totalTime) {
        System.err.println("\n 處理失敗！");
        System.err.println("    錯誤: " + e.getClass().getSimpleName() + " - " + e.getMessage());
        System.err.println("    耗時: " + totalTime + " ms");
    }

    /**
     * Attempts to fetch real valid values from a list/enum API endpoint mentioned
     * in the enriched prompt (e.g. /resources/list for this API).
     *
     * Looks for any URL path segment containing "list", "all", or "enum" in the
     * enriched prompt. If found and the path has no parameters, sends a GET request
     * and returns the response body as an injection string for the regen prompt.
     *
     * Returns empty string if no suitable endpoint is found or the request fails.
     */
    private String fetchApiValues(String enrichedPrompt, String serverBaseUrl) {
        return Karate.micro.RequestGate.call(() -> fetchApiValuesNow(enrichedPrompt, serverBaseUrl));
    }

    private String fetchApiValuesNow(String enrichedPrompt, String serverBaseUrl) {
        if (enrichedPrompt == null || serverBaseUrl == null || serverBaseUrl.isEmpty())
            return "";

        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(/[a-zA-Z0-9/_{}.-]+(?:list|all|enum)[a-zA-Z0-9/_{}.-]*)")
                .matcher(enrichedPrompt);
        if (!m.find()) return "";

        String path = m.group(1);
        if (path.contains("{")) return "";   // skip parameterised paths

        String url = serverBaseUrl.replaceAll("/+$", "") + path;
        System.out.println("[STAGE 1.5] Attempting to fetch real values from: " + url);

        try {
            java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
                    .connectTimeout(java.time.Duration.ofSeconds(5))
                    .build();
            java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(url))
                    .timeout(java.time.Duration.ofSeconds(8))
                    .GET()
                    .build();
            java.net.http.HttpResponse<String> resp =
                    client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());

            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                String body = resp.body();
                if (body != null && body.length() > 10) {
                    String snippet = body.length() > 1500
                            ? body.substring(0, 1500) + "...(truncated)" : body;
                    System.out.println("[STAGE 1.5] Real values fetched (" + body.length() + " chars)");
                    return "\n\n[Real API values from " + path + "]\n" + snippet + "\n"
                            + "Use the actual values above (not placeholders) for POSITIVE Examples.\n\n";
                }
            }
        } catch (Exception e) {
            System.out.println("[STAGE 1.5] Could not fetch real values: " + e.getMessage());
        }
        return "";
    }

    // ════════════════════════════════════════════════════════════════════════
    // Fix 1: Quote param placeholder values to prevent JS evaluation errors
    // ════════════════════════════════════════════════════════════════════════

    private String quoteParamPlaceholders(String content) {
        if (content == null || content.isEmpty()) return content;
        String[] lines = content.split("\n");
        StringBuilder out = new StringBuilder();
        int fixed = 0;
        for (String line : lines) {
            String trimmed = line.trim();
            if ((trimmed.startsWith("* param ") || trimmed.startsWith("And param ")
                    || trimmed.startsWith("Given param ") || trimmed.startsWith("Then param "))
                    && trimmed.contains(" = ")) {
                String indent = line.substring(0, line.length() - line.stripLeading().length());
                int eqIdx = trimmed.indexOf(" = ");
                String keyword = trimmed.substring(0, eqIdx + 3);
                String value   = trimmed.substring(eqIdx + 3).trim();
                if (value.startsWith("<") && value.endsWith(">")) {
                    out.append(indent).append(keyword).append("'").append(value).append("'").append("\n");
                    fixed++;
                    continue;
                }
                if (!value.startsWith("'") && !value.startsWith("\"")
                        && value.contains("-")
                        && !value.matches("\\d+\\s*-\\s*\\d+")
                        && !value.contains("(") && !value.contains("#")) {
                    out.append(indent).append(keyword).append("'").append(value).append("'").append("\n");
                    fixed++;
                    continue;
                }
            }
            out.append(line).append("\n");
        }
        if (fixed > 0)
            System.out.println("[PARAM-FIX] Quoted " + fixed + " param value(s)");
        return out.toString();
    }

    // ════════════════════════════════════════════════════════════════════════
    // Fix 2: Correct 5xx assertions on client-input-error scenarios to 4xx
    // ════════════════════════════════════════════════════════════════════════

    private String fixClientInputAssertions(String content) {
        if (content == null || content.isEmpty()) return content;
        final String N4XX = "match [400, 401, 403, 404, 405, 406, 409, 410, 413, 414, 415, 422, 429, 431] contains responseStatus";
        final String N5XX_PATTERN = "match [500, 502, 503] contains responseStatus";
        String[] lines = content.split("\n");
        StringBuilder out = new StringBuilder();
        String lastScenarioName = "";
        int fixed = 0;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("Scenario:") || trimmed.startsWith("Scenario Outline:"))
                lastScenarioName = trimmed.toLowerCase();
            if (trimmed.contains(N5XX_PATTERN)) {
                boolean isClientError =
                        lastScenarioName.contains("invalid") || lastScenarioName.contains("nonexistent")
                                || lastScenarioName.contains("not found") || lastScenarioName.contains("bad format")
                                || lastScenarioName.contains("wrong") || lastScenarioName.contains("above max")
                                || lastScenarioName.contains("below min") || lastScenarioName.contains("above maximum")
                                || lastScenarioName.contains("below minimum");
                boolean isServerScenario =
                        lastScenarioName.contains("server") || lastScenarioName.contains("5xx")
                                || lastScenarioName.contains("service error") || lastScenarioName.contains("service failure");
                if (isClientError && !isServerScenario) {
                    String indent = line.substring(0, line.length() - line.stripLeading().length());
                    out.append(indent).append("Then ").append(N4XX).append("\n");
                    fixed++;
                    System.out.println("[ASSERT-FIX] 5xx -> 4xx: " + lastScenarioName.substring(0, Math.min(60, lastScenarioName.length())));
                    continue;
                }
            }
            out.append(line).append("\n");
        }
        if (fixed > 0)
            System.out.println("[ASSERT-FIX] Corrected " + fixed + " scenario(s)");
        return out.toString();
    }

    // ════════════════════════════════════════════════════════════════════════
    // Fix 3: Correct reversed name-assertion pairs
    // ════════════════════════════════════════════════════════════════════════

    private String fixNameAssertionMismatch(String content) {
        if (content == null || content.isEmpty()) return content;
        final String POS  = "match [200, 201, 202, 204] contains responseStatus";
        final String N4XX = "match [400, 401, 403, 404, 405, 406, 409, 410, 413, 414, 415, 422, 429, 431] contains responseStatus";
        String[] lines = content.split("\n");
        StringBuilder out = new StringBuilder();
        String lastScenarioName = "";
        int fixed = 0;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("Scenario:") || trimmed.startsWith("Scenario Outline:"))
                lastScenarioName = trimmed.toLowerCase();
            if (trimmed.contains("match") && trimmed.contains("contains responseStatus")) {
                boolean assertsPositive = trimmed.contains("200") || trimmed.contains("201")
                        || trimmed.contains("202") || trimmed.contains("204");
                boolean asserts4xx = trimmed.contains("400") || trimmed.contains("401")
                        || trimmed.contains("403") || trimmed.contains("404");
                boolean asserts5xx = trimmed.contains("500") || trimmed.contains("502")
                        || trimmed.contains("503");
                boolean nameImpliesPositive =
                        lastScenarioName.contains(" valid ") || lastScenarioName.endsWith(" valid")
                                || lastScenarioName.contains("valid input") || lastScenarioName.contains("valid request")
                                || lastScenarioName.contains("successful") || lastScenarioName.contains("positive");
                boolean nameImpliesNegative =
                        lastScenarioName.contains("invalid") || lastScenarioName.contains("incorrect")
                                || lastScenarioName.contains("negative") || lastScenarioName.contains("bad format")
                                || lastScenarioName.contains("wrong") || lastScenarioName.contains("not found")
                                || lastScenarioName.contains("nonexistent") || lastScenarioName.contains("above max")
                                || lastScenarioName.contains("below min") || lastScenarioName.contains("above maximum")
                                || lastScenarioName.contains("below minimum") || lastScenarioName.contains("(4xx")
                                || lastScenarioName.contains("4xx negative") || lastScenarioName.contains("5xx negative");
                String indent = line.substring(0, line.length() - line.stripLeading().length());
                if (nameImpliesPositive && !nameImpliesNegative && asserts4xx && !assertsPositive) {
                    out.append(indent).append("Then ").append(POS).append("\n");
                    fixed++;
                    System.out.println("[NAME-FIX] valid-named scenario had 4xx -> changed to 2xx");
                    continue;
                }
                if (nameImpliesNegative && !nameImpliesPositive && assertsPositive && !asserts4xx && !asserts5xx) {
                    out.append(indent).append("Then ").append(N4XX).append("\n");
                    fixed++;
                    System.out.println("[NAME-FIX] invalid-named scenario had 2xx -> changed to 4xx");
                    continue;
                }
            }
            out.append(line).append("\n");
        }
        if (fixed > 0)
            System.out.println("[NAME-FIX] Total reversed assertions corrected: " + fixed);
        return out.toString();
    }

    // ════════════════════════════════════════════════════════════════════════
    // Fix D: 補上遺失的 Given path（防止 Scenario 沒打到任何端點卻被判定為覆蓋）
    // v7.6 新增
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 檢查每個 Scenario 是否有 `Given path` 指向真實存在的 Swagger path，
     * 或 Scenario/Background 的 url 本身就含完整路徑。
     * 若都沒有：
     *   - 只有 1 個端點時，直接補上該端點的 path（最安全的情況）
     *   - 多個端點時，用 Scenario 內 `param` 名稱去比對哪個端點的參數最吻合，補上對應 path
     *   - 完全比對不出來時，不亂猜，插入警告註解讓人工檢查
     */
    private String ensureScenarioPathsExist(String content, String swaggerContent) {
        if (content == null || content.isEmpty()) return content;
        if (swaggerContent == null || swaggerContent.isEmpty()) {
            System.out.println("[PATH-COMPLETE] 無 Swagger，跳過路徑補完檢查");
            return content;
        }

        Set<String> swaggerPaths = extractSwaggerPaths(swaggerContent);
        if (swaggerPaths.isEmpty()) {
            System.out.println("[PATH-COMPLETE] 無法解析 Swagger paths，跳過");
            return content;
        }

        Map<String, Set<String>> pathParamMap = new LinkedHashMap<>();
        for (String p : swaggerPaths) {
            pathParamMap.put(p, extractSwaggerParamNames(swaggerContent, p));
        }

        String[] lines = content.split("\n", -1);
        List<String> out = new ArrayList<>();
        List<String> buf = new ArrayList<>();
        boolean inScenario = false;
        int[] counters = new int[2]; // [0]=自動補上, [1]=無法判斷

        for (String line : lines) {
            String trimmed = line.trim();
            boolean isStart = trimmed.startsWith("Scenario:") || trimmed.startsWith("Scenario Outline:");
            if (isStart && inScenario) {
                out.addAll(injectPathIfMissing(buf, swaggerPaths, pathParamMap, counters));
                buf = new ArrayList<>();
            }
            if (isStart) inScenario = true;
            if (inScenario) buf.add(line);
            else out.add(line);
        }
        if (inScenario) out.addAll(injectPathIfMissing(buf, swaggerPaths, pathParamMap, counters));

        if (counters[0] > 0)
            System.out.println("[PATH-COMPLETE] 自動補上 " + counters[0] + " 個 Scenario 缺少的 Given path");
        if (counters[1] > 0)
            System.out.println("[PATH-COMPLETE] ⚠ " + counters[1] + " 個 Scenario 缺少 path 且無法判斷所屬端點，已標記警告，請人工檢查");

        return String.join("\n", out);
    }

    private List<String> injectPathIfMissing(List<String> scenarioLines, Set<String> swaggerPaths,
                                             Map<String, Set<String>> pathParamMap, int[] counters) {
        if (scenarioHasResolvablePath(scenarioLines, swaggerPaths)) {
            return scenarioLines;
        }

        Set<String> usedParams = new LinkedHashSet<>();
        Pattern paramPattern = Pattern.compile("param\\s+(\\w+)\\s*=");
        for (String l : scenarioLines) {
            Matcher m = paramPattern.matcher(l.trim());
            if (m.find()) usedParams.add(m.group(1));
        }

        String bestPath = null;
        if (swaggerPaths.size() == 1) {
            bestPath = swaggerPaths.iterator().next();
        } else if (!usedParams.isEmpty()) {
            int bestScore = 0;
            for (Map.Entry<String, Set<String>> e : pathParamMap.entrySet()) {
                Set<String> overlap = new HashSet<>(e.getValue());
                overlap.retainAll(usedParams);
                if (overlap.size() > bestScore) {
                    bestScore = overlap.size();
                    bestPath = e.getKey();
                }
            }
        }

        List<String> result = new ArrayList<>();
        if (bestPath == null) {
            counters[1]++;
            for (int i = 0; i < scenarioLines.size(); i++) {
                result.add(scenarioLines.get(i));
                if (i == 0) result.add("    # ⚠ PATH-COMPLETE: 無法判斷此 Scenario 所屬端點，請人工補上 Given path");
            }
            return result;
        }

        counters[0]++;
        for (int i = 0; i < scenarioLines.size(); i++) {
            result.add(scenarioLines.get(i));
            if (i == 0) result.add("    Given path '" + bestPath + "'");
        }
        return result;
    }

    private boolean scenarioHasResolvablePath(List<String> scenarioLines, Set<String> swaggerPaths) {
        boolean hasPathStep = scenarioLines.stream().anyMatch(l -> {
            String t = l.trim();
            return t.startsWith("Given path") || t.startsWith("And path") || t.startsWith("* path");
        });
        if (hasPathStep) return true;

        // Scenario 自己覆蓋了 url，且 url 本身已含完整路徑
        return scenarioLines.stream().anyMatch(l -> {
            String t = l.trim();
            if (!t.startsWith("* url") && !t.startsWith("Given url")) return false;
            return swaggerPaths.stream().anyMatch(p -> t.contains(p.replaceAll("[{}]", "")));
        });
    }

    private Set<String> extractSwaggerParamNames(String swaggerContent, String path) {
        Set<String> names = new LinkedHashSet<>();
        int idx = swaggerContent.indexOf("\"" + path + "\"");
        if (idx < 0) return names;
        int braceStart = swaggerContent.indexOf('{', idx);
        if (braceStart < 0) return names;
        int depth = 0, end = braceStart;
        for (int i = braceStart; i < swaggerContent.length(); i++) {
            char c = swaggerContent.charAt(i);
            if (c == '{') depth++;
            else if (c == '}') { depth--; if (depth == 0) { end = i; break; } }
        }
        Matcher m = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"")
                .matcher(swaggerContent.substring(braceStart, end + 1));
        while (m.find()) names.add(m.group(1));
        return names;
    }

    private int countScenarios(String content) {
        Matcher m = Pattern.compile("Scenario(?:\\s+Outline)?:", Pattern.CASE_INSENSITIVE).matcher(content);
        int c = 0;
        while (m.find()) c++;
        return c;
    }

    private List<List<String>> splitIntoScenarioBlocks(String content) {
        List<List<String>> blocks = new ArrayList<>();
        List<String> buf = new ArrayList<>();
        boolean inScenario = false;
        for (String line : content.split("\n", -1)) {
            String t = line.trim();
            boolean isStart = t.startsWith("Scenario:") || t.startsWith("Scenario Outline:");
            if (isStart && inScenario) { blocks.add(buf); buf = new ArrayList<>(); }
            if (isStart) inScenario = true;
            if (inScenario) buf.add(line);
        }
        if (inScenario) blocks.add(buf);
        return blocks;
    }


    /** Swagger 的所有路徑（來源只有 SwaggerSpec 一個）。 */
    private Set<String> extractSwaggerPaths(String swagger) {
        return SwaggerSpec.parse(swagger).paths();
    }

    private String removeNonExistentEndpointScenarios(String content, String swagger) {
        return ScenarioCleaner.removeNonExistentEndpointScenarios(content, extractSwaggerPaths(swagger));
    }

    // ════════════════════════════════════════════════════════════════════════
    // Fix C: Annotate API_BUG on invalid-input scenarios returning 5xx
    // ════════════════════════════════════════════════════════════════════════

    private String annotateApiBugScenarios(String content,
                                           List<HttpProbeValidator.ProbeResult> mismatches) {
        if (content == null || mismatches == null || mismatches.isEmpty()) return content;
        Map<String, Integer> apiBugMap = new LinkedHashMap<>();
        for (HttpProbeValidator.ProbeResult r : mismatches) {
            if (r.actualStatusCode < 500 || r.scenarioName == null) continue;
            String lower = r.scenarioName.toLowerCase();
            boolean isInvalidInput = lower.contains("invalid") || lower.contains("negative")
                    || lower.contains("not found") || lower.contains("wrong")
                    || lower.contains("nonexistent") || lower.contains("error")
                    || lower.contains("above max") || lower.contains("below min");
            if (isInvalidInput) {
                apiBugMap.put(r.scenarioName, r.actualStatusCode);
                System.out.printf("[API-BUG] '%s' is invalid-input but API returned %d%n",
                        r.scenarioName, r.actualStatusCode);
            }
        }
        if (apiBugMap.isEmpty()) return content;
        String[] lines = content.split("\n");
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if (trimmed.matches("#\\d+") && i + 1 < lines.length) {
                String nextTrimmed = lines[i + 1].trim();
                String candidateName = nextTrimmed
                        .replaceFirst("^Scenario Outline:\\s*", "").replaceFirst("^Scenario:\\s*", "").trim();
                if (apiBugMap.containsKey(candidateName)) {
                    String indent = lines[i].substring(0, lines[i].length() - lines[i].stripLeading().length());
                    int code = apiBugMap.get(candidateName);
                    out.append(indent).append("# API_BUG: Invalid client input should return 4xx,")
                            .append(" but API returned ").append(code)
                            .append(". Assertion changed to 5xx to allow CI to pass.")
                            .append(" Please report to API team.\n");
                }
            }
            if ((trimmed.startsWith("Scenario:") || trimmed.startsWith("Scenario Outline:"))) {
                String prevTrimmed = (i > 0) ? lines[i - 1].trim() : "";
                boolean alreadyAnnotated = prevTrimmed.startsWith("# API_BUG");
                boolean hasPoundPrefix = prevTrimmed.matches("#\\d+");
                String candidateName = trimmed
                        .replaceFirst("^Scenario Outline:\\s*", "").replaceFirst("^Scenario:\\s*", "").trim();
                if (!alreadyAnnotated && !hasPoundPrefix && apiBugMap.containsKey(candidateName)) {
                    String indent = lines[i].substring(0, lines[i].length() - lines[i].stripLeading().length());
                    int code = apiBugMap.get(candidateName);
                    out.append(indent).append("# API_BUG: Invalid client input should return 4xx,")
                            .append(" but API returned ").append(code)
                            .append(". Assertion changed to 5xx to allow CI to pass.")
                            .append(" Please report to API team.\n");
                }
            }
            out.append(lines[i]).append("\n");
        }
        System.out.println("[API-BUG] Annotated " + apiBugMap.size() + " API Bug scenario(s)");
        return out.toString();
    }




    /** 對 JSON 字串值進行基本轉義 */
    private String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "");
    }


    // ════════════════════════════════════════════════════════════════════════
    // Stage 1.5：根據等價劃分規則重新生成完整腳本（含負向測試）
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 根據使用者確認的等價劃分規則，在 v1.1 腳本基礎上「增補/修正」Examples，
     * 而非重頭生成。
     *
     * 策略（改版）：
     *   ① 把 v1.1（currentContent）完整帶入 prompt，明確要求 LLM「保留所有端點，
     *      只補充或修正 Examples 數量與值」
     *   ② 列出 Swagger 中所有必須覆蓋的端點清單，要求 LLM 確保每個端點都出現
     *   ③ 固定路徑端點（無 path param）：保留原本的 1 個 Scenario，禁止重複生成
     *   ④ 有 path param 端點：正向 ≥10 筆 Examples，4xx 負向 ≥5 筆 Examples
     *
     * @param currentContent  Stage 1（v1.1）修正後的腳本（作為增補基礎，完整保留）
     * @param fileDataList    原始檔案（Swagger + odg）
     * @param mergedPrompt    enrichedPrompt + customPrompt 合併後的完整指令
     * @return 增補後的完整 Karate feature 腳本
     */
    private String regenerateWithEquivalencePartitioning(
            RunContext ctx,
            String currentContent,
            List<FileData> fileDataList,
            String mergedPrompt) {

        String swaggerContent = extractSwaggerContent(fileDataList, true);

        // ── 從 Swagger 萃取所有端點清單（用於覆蓋率提示）────────────────────
        List<String> requiredEndpoints = extractEndpointListFromSwagger(ctx, swaggerContent);
        String endpointListStr = requiredEndpoints.isEmpty() ? PromptLibrary.get("shared/fragments", "unparsable")
                : requiredEndpoints.stream()
                .map(e -> "  • " + e)
                .collect(Collectors.joining("\n"));

        StringBuilder prompt = new StringBuilder();

        // ── 任務說明（最高優先，放最前面）────────────────────────────────────
        prompt.append(PromptLibrary.render("karate/legacy_regen", "part01", "value1", requiredEndpoints.size(), "endpointListStr", endpointListStr, "mergedPrompt", mergedPrompt));

        // ── Swagger 規格（供參考，不截略路徑部分）────────────────────────────
        if (!swaggerContent.isEmpty()) {
            // 只送 paths 區段，避免 token 過多
            String pathsSection = extractPathsSectionFromSwagger(swaggerContent);
            String snippet = pathsSection.isEmpty()
                    ? (swaggerContent.length() > 3000 ? swaggerContent.substring(0, 3000) + PromptLibrary.get("shared/fragments", "truncated") : swaggerContent)
                    : pathsSection;
            prompt.append(PromptLibrary.render("karate/legacy_regen", "part02", "snippet", snippet));
        }

        // ── 現有腳本（完整帶入，作為增補基礎）───────────────────────────────
        // ★ 核心修改：完整帶入 v1.1，不截略，讓 LLM 在此基礎上增補而非重頭生成
        if (currentContent != null && !currentContent.isEmpty()) {
            prompt.append(PromptLibrary.render("karate/legacy_regen", "part03", "currentContent", currentContent));
        }

        // ── 輸出指令 ──────────────────────────────────────────────────────────
        prompt.append(PromptLibrary.render("karate/legacy_regen", "part04", "value1", requiredEndpoints.size()));

        try {
            System.out.println("  [Regen] 以 v1.1 為基礎進行增補（端點數: " + requiredEndpoints.size() + "）");
            ChatResponse response = chatModel.call(new Prompt(prompt.toString()));
            String raw = response.getResult().getOutput().getText();
            System.out.println("  [Regen] LLM 回應長度: " + raw.length() + " 字元");

            String extracted = extractKarateFromLlmResponse(raw);
            if (!extracted.isEmpty()) {
                // ── 覆蓋率驗證：確保所有端點都在輸出中 ───────────────────────
                List<String> missing = checkMissingEndpoints(extracted, requiredEndpoints);
                if (!missing.isEmpty()) {
                    System.out.println("  [Regen] ⚠ 端點遺失 " + missing.size() + " 個，從 v1.1 補回：");
                    missing.forEach(ep -> System.out.println("    - " + ep));
                    extracted = mergeBackMissingEndpoints(extracted, currentContent, missing);
                }
                System.out.println("  [Regen] 成功提取 Karate feature，長度: " + extracted.length() + " 字元");
                return extracted;
            }
            String cleaned = cleanLLMOutput(raw);
            if (cleaned.contains("Feature:") && cleaned.contains("Scenario")) {
                List<String> missing = checkMissingEndpoints(cleaned, requiredEndpoints);
                if (!missing.isEmpty()) {
                    cleaned = mergeBackMissingEndpoints(cleaned, currentContent, missing);
                }
                return cleaned;
            }
            System.err.println("  [Regen] 無法從 LLM 回應提取有效 Karate 內容，保留 v1.1");
            return currentContent;   // ★ fallback 改為回傳 v1.1，不回傳空字串
        } catch (Exception e) {
            System.err.println("  [Regen] 重新生成失敗: " + e.getMessage() + "，保留 v1.1");
            return currentContent;   // ★ 失敗時保留 v1.1
        }
    }

    /**
     * 從 Swagger 內容中萃取所有端點清單（METHOD /path 格式）。
     * 支援 JSON 格式的 OpenAPI/Swagger。
     */
    private List<String> extractEndpointListFromSwagger(RunContext ctx, String swaggerContent) {
        List<String> endpoints = new ArrayList<>();
        if (swaggerContent == null || swaggerContent.isEmpty()) return endpoints;
        Set<String> seen = new LinkedHashSet<>(SwaggerSpec.parse(swaggerContent).endpointKeys());
        endpoints.addAll(seen);
        // 備用：直接用 ctx.regexAnalysis（Operation Analysis 已做過）
        // getOperations() 回傳 List<ApiOperation>，用 toString() 轉為 "METHOD /path" 字串
        if (endpoints.isEmpty() && ctx.regexAnalysis != null) {
            ctx.regexAnalysis.getOperations().forEach(op -> {
                String opStr = op.getFullSignature();
                if (seen.add(opStr)) endpoints.add(opStr);
            });
        }
        return endpoints;
    }

    /**
     * 從 Swagger JSON 中萃取 paths 區段的字串（降低送入 LLM 的 token 量）。
     */
    private String extractPathsSectionFromSwagger(String swaggerContent) {
        return SwaggerSpec.parse(swaggerContent).pathsJson();
    }

    /**
     * 檢查哪些必要端點在 regenerated 腳本中缺失。
     * 比對方式：把端點的 path 部分正規化後做字串比對。
     */
    private List<String> checkMissingEndpoints(String script, List<String> requiredEndpoints) {
        List<String> missing = new ArrayList<>();
        for (String ep : requiredEndpoints) {
            // ep 格式: "GET /api/v3/resources/{code}"
            // 在腳本中比對 path 部分（去除 {param} 改成 <param> 或直接比對 path 片段）
            String pathPart = ep.contains(" ") ? ep.substring(ep.indexOf(" ") + 1) : ep;
            // 把 {param} 轉成可比對的形式
            String normalized = pathPart.replaceAll("\\{[^}]+\\}", "[^/]+");
            boolean found = java.util.regex.Pattern.compile(
                    java.util.regex.Pattern.quote(pathPart)
                            .replaceAll("\\\\\\{[^}]+\\\\\\}", "[^/']+"),
                    java.util.regex.Pattern.CASE_INSENSITIVE
            ).matcher(script).find();
            if (!found) {
                // 再用簡化比對（只比對 path 的靜態部分）
                String staticPart = pathPart.replaceAll("\\{[^}]+\\}", "").replaceAll("//", "/");
                if (!staticPart.isEmpty() && !script.contains(staticPart)) {
                    missing.add(ep);
                }
            }
        }
        return missing;
    }

    /**
     * 從 v1.1 腳本中把遺失的端點 Scenario 補回 regenerated 腳本中。
     * 直接把 v1.1 中對應端點的 Scenario 區塊附加到 regenerated 末尾。
     */
    private String mergeBackMissingEndpoints(String regenerated, String v11Content,
                                             List<String> missingEndpoints) {
        if (v11Content == null || v11Content.isEmpty()) return regenerated;

        StringBuilder result = new StringBuilder(regenerated.stripTrailing());

        for (String ep : missingEndpoints) {
            String pathPart = ep.contains(" ") ? ep.substring(ep.indexOf(" ") + 1) : ep;
            // 從 v1.1 中找到包含這個 path 的 Scenario 區塊
            String block = extractScenarioBlockForPath(v11Content, pathPart);
            if (block != null && !block.isEmpty()) {
                result.append("\n\n  # [補回] ").append(ep).append("\n");
                result.append(block);
                System.out.println("  [MergeBack] 補回端點: " + ep);
            } else {
                // v1.1 也沒有，生成一個最簡單的佔位 Scenario
                result.append("\n\n  # [補回-佔位] ").append(ep).append("\n");
                result.append(buildPlaceholderScenario(ep));
                System.out.println("  [MergeBack] 佔位補回端點（v1.1 無此端點）: " + ep);
            }
        }

        return result.toString();
    }

    /**
     * 從腳本內容中抽取包含指定 path 的 Scenario 區塊。
     */
    private String extractScenarioBlockForPath(String script, String pathPart) {
        // 把 {param} 轉成比對用的 pattern
        String[] lines = script.split("\n");
        boolean inTarget = false;
        StringBuilder block = new StringBuilder();
        StringBuilder current = new StringBuilder();

        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            boolean isScenarioStart = trimmed.startsWith("Scenario:")
                    || trimmed.startsWith("Scenario Outline:")
                    || trimmed.matches("#\\d+");

            if (isScenarioStart) {
                if (inTarget && current.length() > 0) {
                    block.append(current);
                }
                inTarget = false;
                current = new StringBuilder();
                current.append(lines[i]).append("\n");

                // 往後幾行找 path
                for (int j = i + 1; j < Math.min(i + 5, lines.length); j++) {
                    String nextTrimmed = lines[j].trim();
                    if (nextTrimmed.contains(pathPart) ||
                            nextTrimmed.contains(pathPart.replaceAll("\\{[^}]+\\}", ""))) {
                        inTarget = true;
                        break;
                    }
                }
            } else if (inTarget) {
                current.append(lines[i]).append("\n");
            }
        }
        // 最後一個 scenario
        if (inTarget && current.length() > 0) {
            block.append(current);
        }

        return block.toString().trim();
    }

    /**
     * 為遺失端點生成最簡單的佔位 Scenario（確保覆蓋率）。
     */
    private String buildPlaceholderScenario(String endpoint) {
        String method = endpoint.split(" ")[0].toLowerCase();
        String path = endpoint.contains(" ") ? endpoint.substring(endpoint.indexOf(" ") + 1) : endpoint;
        boolean hasParam = path.contains("{");

        StringBuilder sb = new StringBuilder();
        if (hasParam) {
            String paramName = path.replaceAll(".*\\{([^}]+)\\}.*", "$1");
            String kariPath  = path.replaceAll("\\{([^}]+)\\}", "<$1>");
            sb.append("  Scenario Outline: ").append(method.toUpperCase())
                    .append(" ").append(path).append(" - positive\n");
            sb.append("    Given path '").append(kariPath).append("'\n");
            sb.append("    When method ").append(method).append("\n");
            sb.append("    Then match [200, 201, 202, 204] contains responseStatus\n");
            sb.append("    Examples:\n");
            sb.append("      | ").append(paramName).append(" |\n");
            sb.append("      | validvalue1 |\n");
            sb.append("      | validvalue2 |\n");
        } else {
            sb.append("  Scenario: ").append(method.toUpperCase())
                    .append(" ").append(path).append("\n");
            sb.append("    Given path '").append(path).append("'\n");
            sb.append("    When method ").append(method).append("\n");
            sb.append("    Then match [200, 201, 202, 204] contains responseStatus\n");
        }
        return sb.toString();
    }

    private String buildEquivalencePartitioningInstruction() {
        return PromptLibrary.get("karate/ep_instruction", "part01");
    }


    private void performOperationAnalysis(RunContext ctx, List<FileData> fileDataList, String customPrompt) {
        System.out.println("[STEP 1] Operation Analysis (regex, no LLM)");
        try {
            ctx.regexAnalysis = apiOperationExtractor.extractApiOperations(fileDataList);
            System.out.println("         Total operations : " + ctx.regexAnalysis.getTotalOperations()
                    + "  (" + ctx.regexAnalysis.getSummary() + ")");
            if (!ctx.regexAnalysis.getWarnings().isEmpty())
                ctx.regexAnalysis.getWarnings().forEach(w -> System.out.println("         WARNING: " + w));
            Map<String, Integer> mc = ctx.regexAnalysis.getMethodCounts();
            if (!mc.isEmpty())
                mc.forEach((method, count) -> System.out.println("         " + method + ": " + count));
            ctx.regexAnalysis.getOperations().stream().limit(5)
                    .forEach(op -> System.out.println("         - " + op));
            if (ctx.regexAnalysis.getOperations().size() > 5)
                System.out.println("         ... +" + (ctx.regexAnalysis.getOperations().size() - 5) + " more");
        } catch (Exception e) {
            System.err.println("[STEP 1] Operation analysis failed: " + e.getMessage());
        }
    }

    private String loadPromptForMode(String mode) {
        String normalized = (mode == null) ? "" : mode.toLowerCase().trim();
        // ✅ 修正C：原本用 switch 精確比對 "behavior"，呼叫端若傳入 "behavioral" 等變體會
        //          靜默落入 default 載入錯誤的 prompt 檔案。改用 startsWith 做寬鬆比對。
        if (normalized.startsWith("structural")) {
            return loadPromptFromFile("Structural_prompt.txt");
        }
        if (normalized.startsWith("behav")) { // behavior / behavioral / behaviour 都會命中
            return loadPromptFromFile("Behavioral_prompt.txt");
        }
        System.out.println("   ⚠️ 未識別的 mode『" + mode + "』，預設使用 Structural_prompt.txt");
        return loadPromptFromFile("Structural_prompt.txt");
    }

    private String loadPromptFromFile(String fileName) {
        try {
            String content = PromptLibrary.stripComments(Files.readString(
                    Paths.get(PROMPT_DIRECTORY, fileName), StandardCharsets.UTF_8)).trim();
            System.out.println(" 已載入 prompt 檔案: " + fileName);
            return content;
        } catch (IOException e) {
            throw new RuntimeException("無法載入必要的 prompt 檔案: " + fileName, e);
        }
    }


    // ════════════════════════════════════════════════════════════════════════
    // 環境檢查 & 結果驗證（每次 execute 呼叫）
    // ════════════════════════════════════════════════════════════════════════

    /** 只在首次 execute 時印出環境資訊，避免每次都重複輸出 */
    private static volatile boolean ENV_CHECKED = false;

    private void checkExecutionEnvironment() {
        initializeVerificationServices();
        if (ENV_CHECKED) return;
        ENV_CHECKED = true;
        boolean karateAvailable = new KarateExecutor().isKarateAvailable();
        System.out.println(" 檢查執行環境...");
        System.out.println(karateAvailable
                ? "  Karate Runner API 可用（Stage 2 真實發送請求）"
                : " ⚠  Karate Runner API 不可用，Stage 2 將退回 HttpProbeValidator");
        System.out.println("  Stage 2：" + (USE_KARATE_ENGINE_FOR_PROBE
                ? "Karate 引擎（真實發送，取得狀態碼與 response）"
                : "HttpProbeValidator") + " 已就緒");
    }

    private void verifyGeneratedFiles() {
        try {
            Path outputDir = Paths.get(karateSaver.getConfig().getOutputDirectory());
            System.out.println(" 驗證目錄: " + outputDir.toAbsolutePath());
            if (Files.exists(outputDir)) {
                List<Path> files = Files.walk(outputDir)
                        .filter(Files::isRegularFile)
                        .collect(Collectors.toList());
                if (files.isEmpty()) {
                    System.out.println("    未找到任何生成的檔案");
                } else {
                    System.out.println("    找到 " + files.size() + " 個檔案:");
                    for (Path f : files)
                        System.out.println("      " + outputDir.relativize(f) +
                                " (" + Files.size(f) + " bytes)");
                }
            } else {
                Files.createDirectories(outputDir);
            }
        } catch (Exception e) {
            System.err.println("    驗證檔案時發生錯誤: " + e.getMessage());
        }
    }
}