package Karate;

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
 * KarateGeneratorGPT v7.5
 *
 * ════════════════════════════════════════════════════════════════════════════
 * v7.5 變更（本次）：
 *
 *   ✅ 任務 1：4xx 全集補充 409 Conflict
 *      所有 prompt、常數、Fixer 中的 4xx 列表一律補上 409：
 *      [400, 401, 403, 404, 405, 409, 422, 429]
 *      適用：POST 建立重複資源、PUT 版本衝突等業務場景
 *
 *   ✅ 任務 2：自適應測試策略（EP vs 列舉覆蓋）
 *      - EpStrategyDecider 已合併至 SwaggerConstraintAnalyzer（無需新增檔案）
 *      - 分析每個端點的 Swagger 參數約束：
 *          EP_APPLICABLE    → 有 enum/min/max/pattern → 生成正向 + 4xx 負向 Outline
 *          ENUMERATION_ONLY → 無約束的純字串參數 → 只生成正向列舉 Outline，以覆蓋率優先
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

    private final KarateContentExtractor karateExtractor = new KarateContentExtractor();
    private final KarateFileSaver karateSaver;
    private final FewShotManager fewShotManager;
    private TestCaseVerification verificationService;
    private final ApiOperationExtractor apiOperationExtractor = new ApiOperationExtractor();
    private final KarateScriptFixer scriptFixer = new KarateScriptFixer();
    private ApiOperationExtractor.ApiAnalysisResult regexAnalysisResult;

    private final KarataSyntaxDetector syntaxDetector = new KarataSyntaxDetector();
    private final SwaggerBasedValidator swaggerValidator = new SwaggerBasedValidator();
    private final ScenarioExtractor scenarioExtractor = new ScenarioExtractor();
    private ScenarioLLMFixer scenarioLlmFixer;
    private VersionManager versionManager;

    // ✅ v7.4 新增：輕量動態驗證器
    private final SwaggerResponsesAnalyzer responsesAnalyzer = new SwaggerResponsesAnalyzer();
    private final HttpProbeValidator httpProbeValidator = new HttpProbeValidator();
    // ✅ v7.5：EP 策略決策已合併至 SwaggerConstraintAnalyzer
    private final SwaggerConstraintAnalyzer swaggerConstraintAnalyzer = new SwaggerConstraintAnalyzer();
    // ✅ v7.5 新增：端點覆蓋率分析器
    private final KarateCoverageReporter coverageReporter = new KarateCoverageReporter();

    // v7.5 新增：對話式驗證器
    private Karate.InteractiveValidator interactiveValidator;
    private boolean interactiveMode = false;  // 預設關閉
    private String execSessionId = "";        // 由外部輸入
    /** v3.1：每個 Endpoint 最多問幾個問題（0 = 使用預設 2~3 個） */
    private int maxQuestionsPerEndpoint = 0;

    @Autowired
    private KarateExecutorConfig executorConfig;

    private static final String PROMPT_DIRECTORY = "prompts";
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
            KarateExecutor.ExecutorConfig execConfig = KarateExecutor.ExecutorConfig.defaultConfig()
                    .timeoutSeconds(30).cleanupTempFiles(true).verboseOutput(false);
            this.verificationService = new TestCaseVerification(chatModel, execConfig);
        }
    }

    private void initializeVersionManager() {
        if (this.versionManager == null)
            this.versionManager = new VersionManager();
    }

    private void initializeLLMFixer() {
        if (this.scenarioLlmFixer == null)
            this.scenarioLlmFixer = new ScenarioLLMFixer(chatModel);
    }

    private void initializeInteractiveValidator() {
        if (this.interactiveValidator == null)
            this.interactiveValidator = new Karate.InteractiveValidator(chatModel);
    }

    public void enableInteractiveMode(String sessionId) {
        this.interactiveMode = true;
        this.execSessionId   = sessionId;
        initializeInteractiveValidator();
        System.out.println(" [OK] 對話式驗證已開啟 (Session: " + sessionId + ")");
    }

    public void disableInteractiveMode() {
        this.interactiveMode = false;
        this.execSessionId   = "";
    }

    /**
     * v3.1：設定每個 Endpoint 的最大問題數量。
     * 0 或負數 = 使用 LLM 預設（2~3 個）；正數 = 限制至多 N 個。
     * 端點很多時建議設 1~2 以縮短等待時間。
     */
    public void setMaxQuestionsPerEndpoint(int max) {
        this.maxQuestionsPerEndpoint = Math.max(0, max);
        System.out.println(" [OK] 每 Endpoint 最大問題數設為: " +
                (this.maxQuestionsPerEndpoint == 0 ? "預設(2~3)" : this.maxQuestionsPerEndpoint));
    }

    // ════════════════════════════════════════════════════════════════════════
    // 主要執行方法
    // ════════════════════════════════════════════════════════════════════════

    public void execute(String mode, List<FileData> fileDataList) throws Exception {
        execute(mode, fileDataList, null, "light");
    }

    public void execute(String mode, List<FileData> fileDataList, String customPrompt) throws Exception {
        execute(mode, fileDataList, customPrompt, "standard");
    }

    public void execute(String mode, List<FileData> fileDataList, String customPrompt,
                        String verificationMode) throws Exception {
        initializeVerificationServices();
        initializeVersionManager();
        initializeLLMFixer();
        // Allow reassignment (swagger completeness may replace the list)
        List<FileData> mutableFileList = new ArrayList<>(fileDataList);

        System.out.println("=".repeat(80));
        System.out.println(" LATGA Karate 測試生成工具 v7.5 - " + mode.toUpperCase() + " 模式"
                + (interactiveMode ? " [" + execSessionId + "]" : ""));
        System.out.println(" 驗證模式: " + verificationMode.toUpperCase() +
                (customPrompt != null && !customPrompt.trim().isEmpty() ? " (含自定義指令)" : ""));
        System.out.println("=".repeat(80));

        long startTime = System.currentTimeMillis();

        try {
            checkExecutionEnvironment();

            System.out.println("\n " + mode.toUpperCase() + " 模式已啟動");

            if (mutableFileList == null || mutableFileList.isEmpty())
                throw new IllegalArgumentException("未提供任何檔案");

            System.out.println(" 已接收 " + mutableFileList.size() + " 個文件");
            for (FileData f : mutableFileList)
                System.out.println("    " + f.getFileName() + " (大小: " + f.getContent().length() + " 字元)");

            processCustomPrompt(customPrompt);

            // 步驟 1：操作分析
            System.out.println("\n 步驟 1：執行操作數分析...");
            performOperationAnalysis(mutableFileList, customPrompt);

            // 步驟 2：LLM 生成
            System.out.println("\n 步驟 2：載入 prompt 並開始 AI 分析...");
            String initialAiResponse = generateInitialContent(mode, mutableFileList, customPrompt);

            // 步驟 3：暫存 v1.0
            System.out.println("\n 步驟 3：暫存 v1.0（LLM 原始輸出）");
            versionManager.setFeatureNameFromContent(initialAiResponse);
            versionManager.saveVersion("v1.0", initialAiResponse, "LLM 原始輸出");

            // 【第一階段】靜態語法驗證和修復
            System.out.println("\n" + "═".repeat(80));
            System.out.println("【第一階段】靜態語法驗證和修復");
            System.out.println("═".repeat(80));

            String phase1Content = performStage1Validation(
                    initialAiResponse, mutableFileList, customPrompt, verificationMode);

            String verifiedContent = phase1Content;
            if (verificationMode.equalsIgnoreCase("comprehensive") ||
                    verificationMode.equalsIgnoreCase("standard") ||
                    verificationMode.equalsIgnoreCase("quick")) {
                System.out.println("\n 原有 " + verificationMode.toUpperCase() + " 模式驗證（可選）");
                verifiedContent = processContentWithVerification(
                        mutableFileList, phase1Content, customPrompt, verificationMode);
            }

            // ══════════════════════════════════════════════════════════════
            // Stage 1.5: Global Q&A (one session, ask once, get EP rules)
            // ══════════════════════════════════════════════════════════════
            if (interactiveMode && interactiveValidator != null) {
                System.out.println("\n" + "-".repeat(80));
                System.out.println("[STAGE 1.5] Global Q&A -> Equivalence Partitioning Rules");
                System.out.println("-".repeat(80));

                String enrichedPrompt = interactiveValidator.runGlobalQaSession(
                        verifiedContent, mutableFileList, execSessionId, 300,
                        maxQuestionsPerEndpoint);

                if (enrichedPrompt != null && !enrichedPrompt.isEmpty()) {
                    System.out.println("[STAGE 1.5] User rules received - regenerating scripts");

                    // Fetch real valid values from any list API the user mentioned
                    String serverBaseUrl = extractServerUrlFromSwagger(mutableFileList);
                    String realValuesInjection = fetchApiValues(enrichedPrompt, serverBaseUrl);
                    if (!realValuesInjection.isEmpty())
                        System.out.println("[STAGE 1.5] Real API values injected into prompt");

                    String mergedPromptForRegen = (customPrompt != null && !customPrompt.trim().isEmpty()
                            ? customPrompt + "\n\n" : "")
                            + enrichedPrompt
                            + realValuesInjection
                            + buildEquivalencePartitioningInstruction();

                    String regeneratedContent = regenerateWithEquivalencePartitioning(
                            verifiedContent, mutableFileList, mergedPromptForRegen);

                    if (regeneratedContent != null && !regeneratedContent.isEmpty()
                            && regeneratedContent.contains("Scenario")) {
                        System.out.println("[STAGE 1.5] Regeneration OK: " + regeneratedContent.length() + " chars");

                        // ── ★ 覆蓋率重新驗證（Stage 1.5 後）────────────────────────
                        // 確保 regeneratedContent 覆蓋所有 Swagger 端點
                        // 若有遺失，從 verifiedContent（v1.1）補回
                        String swaggerForCheck = extractSwaggerContent(mutableFileList, true);
                        List<String> requiredEps = extractEndpointListFromSwagger(swaggerForCheck);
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
                        regeneratedContent = fixYearColumnFormat(regeneratedContent);
                        regeneratedContent = removeNonExistentEndpointScenarios(
                                regeneratedContent, extractSwaggerContent(mutableFileList, true));
                        regeneratedContent = cleanExamplesValues(regeneratedContent);
                        regeneratedContent = deduplicateAndValidateScenarios(regeneratedContent);
                        versionManager.saveVersion("v1.5", regeneratedContent, "Global Q&A regen");
                        verifiedContent = regeneratedContent;

                        KarateScriptFixer.FixResult regenFix = scriptFixer.fixKarateScript(verifiedContent);
                        if (regenFix.isSuccess() && regenFix.getFixCount() > 0) {
                            verifiedContent = regenFix.getFixedContent();
                            System.out.println("[STAGE 1.5] Fixer cleaned " + regenFix.getFixCount() + " item(s)");
                        }
                        verifiedContent = injectBackgroundIfMissing(verifiedContent, mutableFileList);
                        verifiedContent = ensureScenarioNumbers(verifiedContent);
                        String preStage2 = splitMixedStatusAssertions(verifiedContent);
                        if (!preStage2.equals(verifiedContent)) {
                            System.out.println("[STAGE 1.5] Mixed assertions corrected before Stage 2");
                            verifiedContent = preStage2;
                        }
                    } else {
                        System.out.println("[STAGE 1.5] Regeneration failed - retaining Stage 1 output");
                    }
                    customPrompt = mergedPromptForRegen;
                } else {
                    System.out.println("[STAGE 1.5] No user rules received - skipping regen");
                }
            }

            // 【第二階段】輕量動態驗證（Swagger responses 推論 + HttpClient 探測）
            System.out.println("\n" + "═".repeat(80));
            System.out.println("【第二階段】輕量動態驗證");
            System.out.println("═".repeat(80));

            String swaggerContent = extractSwaggerContent(mutableFileList, true);
            String finalContent = performStage2Validation(
                    verifiedContent, swaggerContent, customPrompt);

            // 步驟 11：暫存 v2.0
            System.out.println("\n 步驟 11：暫存 v2.0（最終版）");
            versionManager.saveVersion("v2.0", finalContent, "最終版本");

            // 步驟 12：保存
            System.out.println("\n 步驟 12：保存測試檔案到本地...");
            saveContentWithMetadata(finalContent, mutableFileList, customPrompt, verificationMode);

            // 步驟 13：驗證生成結果
            System.out.println("\n 步驟 13：驗證生成結果...");
            verifyGeneratedFiles();

            // 步驟 14：端點覆蓋率分析
            KarateCoverageReporter.CoverageReport coverageReport = null;
            try {
                // 直接使用已取得的 swaggerContent，不再重複 extract（避免 mutableFileList 被修改後取到空值）
                if (swaggerContent != null && !swaggerContent.isEmpty()) {
                    // 讀取實際寫到磁碟的最終 .feature 檔案內容進行覆蓋率分析
                    String actualSavedScript = readLatestKarateOutput();
                    String scriptForCoverage = (actualSavedScript != null && !actualSavedScript.isEmpty())
                            ? actualSavedScript : finalContent;
                    coverageReport = coverageReporter.analyzeAndPrint(scriptForCoverage, swaggerContent);
                } else {
                    System.out.println("\n 步驟 14：跳過覆蓋率分析（未提供 Swagger 規格）");
                }
            } catch (Exception coverageEx) {
                System.out.println("\n 步驟 14：覆蓋率分析發生例外 - " + coverageEx.getMessage());
            }

            versionManager.printVersionHistory();

            long totalTime = System.currentTimeMillis() - startTime;
            displayCompletionSummary(totalTime, customPrompt, verificationMode, coverageReport);

        } catch (Exception e) {
            handleExecutionError(e, System.currentTimeMillis() - startTime);
            throw e;
        } finally {
            System.out.println("=".repeat(80));
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 【第一階段】靜態語法驗證和修復（保持不變）
    // ════════════════════════════════════════════════════════════════════════

    private String performStage1Validation(String initialContent, List<FileData> fileDataList,
                                           String customPrompt, String verificationMode) {
        System.out.println("\n 步驟 4：驗證（收集所有問題）");

        System.out.println("\n   步驟 4-1：Detector 偵測語法問題...");
        KarataSyntaxDetector.DetectionResult syntaxResult = syntaxDetector.detect(initialContent);
        System.out.println(String.format("    發現 %d 個問題（涵蓋 %d 個 Scenario）",
                syntaxResult.problems.size(), syntaxResult.totalScenarios));

        System.out.println("\n   步驟 4-2：Swagger 驗證 API 規格（含 URL + Status Code 靜態驗證）...");
        String swaggerContent = extractSwaggerContent(fileDataList, true);
        SwaggerBasedValidator.ValidationResult swaggerResult =
                swaggerValidator.validate(initialContent, swaggerContent);
        System.out.println(String.format("    Swagger 問題：%d 個", swaggerResult.issues.size()));
        swaggerResult.issues.stream()
                .filter(i -> i.type.equals("StatusCode不在Swagger中") || i.type.equals("URL不在Swagger中"))
                .forEach(i -> System.out.println("     • [" + i.type + "] "
                        + i.scenarioName + ": " + i.description));
        if (!swaggerContent.isEmpty() && swaggerResult.coverage != null) {
            System.out.println(String.format("    API 覆蓋率：%.1f%% (%d/%d)",
                    swaggerResult.coverage.coveragePercentage,
                    swaggerResult.coverage.coveredEndpoints,
                    swaggerResult.coverage.totalEndpoints));
            if (!swaggerResult.coverage.isSufficient())
                System.out.println("      覆蓋率低於 80%");
        }

        boolean hasProblems = !syntaxResult.problems.isEmpty() || swaggerResult.hasIssues();

        String workingContent = initialContent;
        if (!hasProblems) {
            System.out.println("\n   第一階段驗證通過，無需修正");
        } else {
            System.out.println("\n 步驟 5：LLM 修正問題");
            workingContent = fixProblems(initialContent, syntaxResult.problems,
                    swaggerResult.issues, swaggerContent, customPrompt);

            System.out.println("\n️  步驟 6：Fixer 清理");
            KarateScriptFixer.FixResult fixResult = scriptFixer.fixKarateScript(workingContent);
            if (fixResult.isSuccess() && fixResult.getFixCount() > 0) {
                workingContent = fixResult.getFixedContent();
                System.out.println("   Fixer 修正了 " + fixResult.getFixCount() + " 項");
            }
        }

        workingContent = injectBackgroundIfMissing(workingContent, fileDataList);
        // v7.6 新增：確保每個 Scenario 都有能打到正確端點的 Given path，避免「有 Background url 但沒 path」的假覆蓋
        workingContent = ensureScenarioPathsExist(workingContent, extractSwaggerContent(fileDataList, true));
        workingContent = ensureScenarioNumbers(workingContent);
        workingContent = deduplicateAndValidateScenarios(workingContent);

        System.out.println("\n 步驟 7：暫存 v1.1（語法修復版）");
        versionManager.saveVersion("v1.1", workingContent, "第一階段修正完成");
        System.out.println("\n   第一階段修正完成");
        return workingContent;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 【第二階段】輕量動態驗證（v7.4 新架構）
    // ════════════════════════════════════════════════════════════════════════

    /** Maximum repair iterations to prevent infinite loops */
    private static final int MAX_REPAIR_ITERATIONS = 3;

    private String performStage2Validation(String phase1Content, String swaggerContent,
                                           String customPrompt) {
        // Pre-pass: fix mixed assertions before HTTP probe
        String preCleaned = splitMixedStatusAssertions(phase1Content);
        if (!preCleaned.equals(phase1Content)) {
            System.out.println("[STAGE 2 PRE] Mixed assertions corrected before HTTP probe");
            phase1Content = preCleaned;
        }

        System.out.println("\n[STEP 8] Layer A - Swagger Static Analysis");
        SwaggerResponsesAnalyzer.AnalysisResult responsesResult =
                responsesAnalyzer.analyze(phase1Content, swaggerContent);
        System.out.println("         Swagger issues: " + responsesResult.issues.size());

        System.out.println("\n[STEP 9] Layer B - HTTP Probe");
        HttpProbeValidator.ProbeReport probeReport = httpProbeValidator.probe(phase1Content);
        List<HttpProbeValidator.ProbeResult> realMismatchList = probeReport.mismatches.stream()
                .filter(r -> r.url == null || (!r.url.contains("<") && !r.url.contains("''")))
                .collect(java.util.stream.Collectors.toList());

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

        System.out.println("         Real mismatches: " + realMismatchList.size());
        if (!realMismatchList.isEmpty())
            realMismatchList.forEach(r -> System.out.println(
                    "         - '" + r.scenarioName + "'  " + r.method + " " + r.url
                            + "  asserted=" + r.assertedCodes + "  actual=" + r.actualStatusCode));

        boolean hasResponsesIssues = responsesResult.hasIssues();
        boolean hasRealMismatches  = !realMismatchList.isEmpty();
        int totalIssues = responsesResult.issues.size() + realMismatchList.size();

        System.out.println("\n[STAGE 2 SUMMARY] Issues found: " + totalIssues);

        if (!hasResponsesIssues && !hasRealMismatches) {
            System.out.println("[STAGE 2 RESULT] PASS - Issues: 0 | Resolved: 0 | Remaining: 0");
            return phase1Content;
        }

        // ── Self-repair loop (up to MAX_REPAIR_ITERATIONS) ─────────────────
        String working = phase1Content;
        int remainingIssues = totalIssues;

        for (int iter = 1; iter <= MAX_REPAIR_ITERATIONS; iter++) {
            System.out.println("\n[STEP 10] LLM Repair (iteration " + iter + "/" + MAX_REPAIR_ITERATIONS + ")");
            String fixed = fixDynamicErrors(working, responsesResult, probeReport, customPrompt, swaggerContent);

            KarateScriptFixer.FixResult fr = scriptFixer.fixKarateScript(fixed);
            if (fr.isSuccess() && fr.getFixCount() > 0) {
                fixed = fr.getFixedContent();
                System.out.println("         Fixer cleaned " + fr.getFixCount() + " item(s)");
            }

            // Re-probe to check if issues were actually fixed
            System.out.println("         Re-probing to verify repair...");
            HttpProbeValidator.ProbeReport reProbeReport = httpProbeValidator.probe(fixed);
            List<HttpProbeValidator.ProbeResult> remaining = reProbeReport.mismatches.stream()
                    .filter(r -> r.url == null || (!r.url.contains("<") && !r.url.contains("''")))
                    .collect(java.util.stream.Collectors.toList());

            int resolvedThisIter = remainingIssues - remaining.size();
            remainingIssues = remaining.size();
            working = fixed;

            System.out.println("         Resolved this iteration: " + resolvedThisIter
                    + " | Remaining: " + remainingIssues);

            if (remainingIssues == 0) {
                System.out.println("[STAGE 2 RESULT] All issues resolved after " + iter + " iteration(s)");
                break;
            }

            if (iter == MAX_REPAIR_ITERATIONS && remainingIssues > 0) {
                System.out.println("[STAGE 2 RESULT] Max iterations reached. "
                        + "Issues found: " + totalIssues
                        + " | Resolved: " + (totalIssues - remainingIssues)
                        + " | Remaining: " + remainingIssues);
                // Update for next iteration with the remaining mismatches
                probeReport = reProbeReport;
            } else if (remainingIssues > 0) {
                // Feed remaining issues back into next iteration
                probeReport = reProbeReport;
            }
        }

        return working;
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
    private String fixDynamicErrors(String content,
                                    SwaggerResponsesAnalyzer.AnalysisResult responsesResult,
                                    HttpProbeValidator.ProbeReport probeReport,
                                    String customPrompt,
                                    String swaggerContent) {

        // 過濾假陽性（URL 含 <param> 殘留 或 '' 空字串）
        List<HttpProbeValidator.ProbeResult> trueMismatches = new ArrayList<>();
        for (HttpProbeValidator.ProbeResult r : probeReport.mismatches) {
            if (r.url != null && (r.url.contains("<") || r.url.contains("''"))) {
                System.out.println("  [Stage2] 跳過假陽性：" + r.url);
                continue;
            }
            trueMismatches.add(r);
        }

        boolean hasResponsesIssues = responsesResult.hasIssues();
        boolean hasTrueMismatches  = !trueMismatches.isEmpty();

        if (!hasResponsesIssues && !hasTrueMismatches) {
            System.out.println("  [Stage2] 過濾假陽性後無真實問題，跳過 LLM 修正");
            return content;
        }

        StringBuilder prompt = new StringBuilder();
        prompt.append("你是 Karate 測試腳本修正專家。請根據 HTTP 探測結果修正以下腳本的斷言。\n\n");

        // ── 三個嚴格分離的等價類別 ────────────────────────────────────────
        prompt.append("【斷言規則 — 三個等價類別必須嚴格分離，不可混合】\n\n");

        prompt.append("等價類別 1：正向測試（合法輸入，API 應正常處理）\n");
        prompt.append("  Then match [200, 201, 202, 204] contains responseStatus\n");
        prompt.append("  適用：有效的資源參數、正常的業務請求、合法的邊界輸入值\n\n");

        prompt.append("等價類別 2：4xx 負向測試（用戶端錯誤，API 拒絕請求）\n");
        prompt.append("  Then match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus\n");
        prompt.append("  適用：不存在的資源（404）、格式錯誤的輸入（400）、未授權（401/403）、超出範圍的參數值\n\n");

        prompt.append("等價類別 3：5xx 負向測試（伺服器錯誤，服務異常）\n");
        prompt.append("  Then match [500, 502, 503] contains responseStatus\n");
        prompt.append("  適用：服務崩潰、第三方依賴失敗（通常難以主動觸發）\n\n");

        prompt.append("❌ 絕對禁止的寫法：\n");
        prompt.append("  Then status 200                                    ← 禁止單一 code\n");
        prompt.append("  Then match [400, 500] contains responseStatus      ← 禁止 4xx+5xx 混合\n");
        prompt.append("  Then match [200, 400] contains responseStatus      ← 禁止正向+負向混合\n");
        prompt.append("  Then match [400, 401, 402, 403, 404, 405, 409, 422, 429, 500, 503] ← 禁止三者混合\n\n");

        prompt.append("【判斷依據】根據 HTTP 實際回傳決定，不依賴 Scenario 名稱猜測：\n");
        prompt.append("  實際回傳 2xx → 改為等價類別 1（正向全集）\n");
        prompt.append("  實際回傳 4xx → 改為等價類別 2（4xx 全集）\n");
        prompt.append("  實際回傳 5xx → 改為等價類別 3（5xx 全集）\n\n");

        // ── HTTP 探測結果 ─────────────────────────────────────────────────
        if (hasTrueMismatches) {
            prompt.append("【HTTP 探測結果（以此為修正依據）】\n");
            for (HttpProbeValidator.ProbeResult r : trueMismatches) {
                int actual = r.actualStatusCode;
                String assertedStr = r.assertedCodes.toString();
                String correctAssertion;
                if (actual >= 200 && actual < 300) {
                    correctAssertion = "→ 改為正向全集：match [200, 201, 202, 204]";
                } else if (actual >= 400 && actual < 500) {
                    correctAssertion = "→ 改為 4xx 全集：match [400, 401, 403, 404, 405, 409, 422, 429]";
                } else if (actual >= 500) {
                    correctAssertion = "→ 改為 5xx 全集：match [500, 502, 503]";
                } else {
                    correctAssertion = "→ 無法判斷，請保留原斷言";
                }
                prompt.append(String.format("  Scenario '%s'\n", r.scenarioName));
                prompt.append(String.format("    %s %s\n", r.method, r.url));
                prompt.append(String.format("    現有斷言：%s  實際回傳：%d\n", assertedStr, actual));
                prompt.append(String.format("    %s\n\n", correctAssertion));
            }
        }

        // ── Swagger 靜態問題 ───────────────────────────────────────────────
        if (hasResponsesIssues) {
            prompt.append("【Swagger responses 定義問題】\n");
            for (SwaggerResponsesAnalyzer.AnalysisIssue issue : responsesResult.issues) {
                prompt.append(String.format("  Scenario '%s'：%s\n",
                        issue.scenarioName, issue.description));
            }
            prompt.append("\n");
        }

        // ── Swagger 端點覆蓋提醒 ──────────────────────────────────────────────
        if (swaggerContent != null && !swaggerContent.isBlank()) {
            List<String> allEndpoints = extractEndpointListFromSwagger(swaggerContent);
            if (!allEndpoints.isEmpty()) {
                prompt.append("【⚠️ Swagger 端點覆蓋提醒 — 修正後必須自我檢查】\n\n");
                prompt.append("Swagger 規格定義了以下 ").append(allEndpoints.size())
                        .append(" 個端點，你的輸出必須涵蓋全部，不得遺漏任何一個：\n");
                for (String ep : allEndpoints) {
                    prompt.append("  - ").append(ep).append("\n");
                }
                prompt.append("\n✅ 強制要求：輸出的 Karate 腳本中，上列每個端點都必須至少有一個對應的 Scenario。\n");
                prompt.append("❌ 禁止因修正斷言而意外刪除或遺漏任何端點的 Scenario。\n");
                prompt.append("❌ 禁止生成重複的測試案例：同一端點相同 HTTP 方法 + 相同輸入值 + 相同斷言類別 = 重複，必須刪除多餘的那個。\n\n");
            }
        }

        prompt.append("【需要修正的完整 Karate 腳本】\n```karate\n")
                .append(content).append("\n```\n\n");

        if (customPrompt != null && !customPrompt.trim().isEmpty())
            prompt.append("【額外要求】\n").append(customPrompt).append("\n\n");

        prompt.append("【輸出要求】\n");
        prompt.append("1. 只修正 HTTP 探測顯示有問題的 Scenario 斷言\n");
        prompt.append("2. 不修改 Examples 的測試值，不修改路徑\n");
        prompt.append("3. 每個 Scenario 只能使用三個等價類別之一，不可混合\n");
        prompt.append("4. 確認輸出腳本涵蓋【Swagger 端點覆蓋提醒】中列出的所有端點，不得遺漏\n");
        prompt.append("5. 移除任何重複的測試案例（相同端點 + 相同輸入 + 相同斷言類別視為重複）\n");
        prompt.append("6. 只回傳完整 Karate feature 腳本，不加任何解釋\n");

        try {
            ChatResponse response = chatModel.call(new Prompt(prompt.toString()));
            String cleaned = cleanLLMOutput(response.getResult().getOutput().getText());
            return cleaned.isEmpty() ? content : cleaned;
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
                "$1" + background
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
        System.out.println("  步驟 5-1：收集有問題的 Scenario");
        Set<String> errorScenarioNames = new HashSet<>();
        syntaxProblems.forEach(p -> errorScenarioNames.add(p.scenarioName));
        swaggerIssues.forEach(i -> errorScenarioNames.add(i.scenarioName));

        if (errorScenarioNames.isEmpty()) {
            System.out.println("    無需修正");
            return content;
        }

        System.out.println("  步驟 5-2：分離 Scenarios");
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
        System.out.println("  步驟 5-3：LLM 修正錯誤的 Scenarios（保留 Examples 行數）");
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
            System.out.printf("     原始 Examples 資料行數 - '%s'：%d 行%n", name, dataRows);
        });

        String fixedBody = scenarioLlmFixer.fixProblematicScenarios(
                correctMap, errorMap, problemsByScenario, swaggerContent, background);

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

        System.out.println("  步驟 5-4：補回 Feature: 宣告");
        if (fixedBody.trim().startsWith("Feature:")) return fixedBody;
        return (featureLine != null && !featureLine.trim().isEmpty()
                ? featureLine + "\n" : "") + fixedBody;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 原有驗證流程
    // ════════════════════════════════════════════════════════════════════════

    private String processContentWithVerification(List<FileData> fileDataList, String initialContent,
                                                  String customPrompt, String verificationMode) {
        switch (verificationMode.toLowerCase()) {
            case "none":          return initialContent;
            case "light":         return performLightVerification(initialContent);
            case "quick":         return performQuickVerification(initialContent);
            case "standard":      return performStandardVerification(fileDataList, initialContent, customPrompt);
            case "comprehensive": return performComprehensiveVerification(fileDataList, initialContent, customPrompt);
            default:              return performLightVerification(initialContent);
        }
    }

    private String performLightVerification(String content) {
        KarateScriptFixer.FixResult fr = scriptFixer.fixKarateScript(content);
        return (fr.isSuccess() && fr.getFixCount() > 0) ? fr.getFixedContent() : content;
    }

    private String performQuickVerification(String content) {
        verificationService.performPhase1Validation(content);
        return content;
    }

    private String performStandardVerification(List<FileData> fileDataList,
                                               String content, String customPrompt) {
        verificationService.performPhase1Validation(content);
        KarateScriptFixer.FixResult fr = scriptFixer.fixKarateScript(content);
        return (fr.isSuccess() && fr.getFixCount() > 0) ? fr.getFixedContent() : content;
    }

    private String performComprehensiveVerification(List<FileData> fileDataList,
                                                    String content, String customPrompt) {
        verificationService.performPhase1Validation(content);
        verificationService.performComprehensiveVerification(content, fileDataList, customPrompt, null);
        return content;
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

    public void executeSimplified(String mode, List<FileData> fileDataList,
                                  String customPrompt) throws Exception {
        execute(mode, fileDataList, customPrompt, "none");
    }

    public void executeSimplified(String mode, List<FileData> fileDataList) throws Exception {
        executeSimplified(mode, fileDataList, null);
    }

    public VersionManager getVersionManager() {
        initializeVersionManager();
        return versionManager;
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
        Pattern pathKeyPattern = Pattern.compile("['\"]?(/[a-zA-Z0-9/_{}\\-.~%+]*)['\"]?\\s*:");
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

    private String generateInitialContent(String mode, List<FileData> fileDataList,
                                          String customPrompt) throws Exception {
        String mainPrompt    = loadPromptForMode(mode);

        // ── 在主 prompt 最前面注入「正向/負向判斷 + 全集斷言」強制規則 ──────────
        String assertionRules =
                "【Karate 測試生成最高優先規則 — 必須在生成每個 Scenario 前先執行】\n\n" +

                        "═══ 三種合法的全集斷言（絕對禁止混合）═══\n\n" +
                        "① 正向（合法輸入，預期 API 成功處理）：\n" +
                        "  Then match [200, 201, 202, 204] contains responseStatus\n\n" +
                        "② 4xx 負向（用戶端錯誤：不存在的資源、格式錯誤、未授權）：\n" +
                        "  Then match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus\n\n" +
                        "③ 5xx 負向（伺服器錯誤：服務崩潰、第三方依賴失敗）：\n" +
                        "  Then match [500, 502, 503] contains responseStatus\n\n" +
                        "❌ 嚴格禁止 4xx 和 5xx 出現在同一個 match 清單\n" +
                        "❌ 嚴格禁止 2xx 和 4xx/5xx 出現在同一個 match 清單\n" +
                        "❌ 禁止 Then status 200 / Then status 400（單一 code）\n" +
                        "❌ 禁止 match [200] / match [400, 404]（部分集合）\n" +
                        "❌ 禁止 match [200, 400, 404]（混合正負向）\n" +
                        "❌ 禁止 expectedStatus 欄位 / Then status <expectedStatus>\n" +
                        "❌ 禁止把正向和負向 Examples 放在同一個 Outline\n\n" +

                        "═══ 【關鍵規則】完全無參數的端點禁止生成負向 Scenario ═══\n\n" +
                        "如果 endpoint 完全沒有任何參數（path 沒有 {param} 佔位符，也沒有 query / header / body 參數），例如：\n" +
                        "  GET /system/health    ← 固定路徑，沒有參數\n" +
                        "  GET /system/version    ← 固定路徑，沒有參數\n" +
                        "→ 這些端點只能有「1 個」正向 Scenario，完全禁止生成負向 Scenario，也禁止重複生成多個內容相同的正向 Scenario。\n" +
                        "   原因：沒有可以傳入錯誤值的參數，負向測試沒有意義；也沒有不同的輸入組合可變化，重複生成沒有意義。\n" +
                        "→ 且必須用普通 Scenario（不是 Scenario Outline），不加 Examples 表格。\n" +
                        "→ 此規則優先權高於下方【每個端點的 Scenario 數量與分配】規則：下方的「5 個 2xx + 5 個 4xx」只適用於『有參數』的端點，完全無參數的端點不適用，永遠只生成 1 個正向 Scenario。\n\n" +
                        "❌ 禁止：為完全無參數的端點生成任何 4xx 或 5xx 負向 Scenario\n" +
                        "❌ 禁止：為完全無參數的端點生成 Scenario Outline + dummy Examples 欄位\n" +
                        "❌ 禁止：為完全無參數的端點重複生成多個正向 Scenario（1 個就好，不要為了湊數量重複）\n\n" +

                        "═══ 【強制規則】每個「有參數」端點的 Scenario 數量與分配 ═══\n\n" +
                        "⚠️ 本規則只適用於『有參數』的端點（path / query / header / body 任一種有參數即算）。\n" +
                        "   完全無參數的端點請套用上一條規則：只生成 1 個正向 Scenario，不要套用以下的數量規則。\n\n" +
                        "以「端點（Endpoint）」為基準，從整體商務邏輯與參數組合的角度出發，\n" +
                        "不要針對單一參數做機械式的重複生成。\n\n" +
                        "下面的數量規則對所有『有參數』端點一視同仁，不管稍後【端點測試策略】段落把\n" +
                        "它分類成「可等價劃分」還是「無約束/列舉覆蓋」都一樣 —— 那段只是告訴你「怎麼挑值」\n" +
                        "（有約束就用合法邊界值 vs 違反約束的值；沒約束就用代表性值 vs 明顯無效的值），\n" +
                        "不影響這裡規定的數量，兩種情況都一樣要 5 正 5 負，沒有例外。\n\n" +
                        "每個「有參數」的端點總案例數量控制在 10 個左右，HTTP Status 分配如下（嚴格執行）：\n" +
                        "  ✅ 5 個 2xx 系列（正向案例）：\n" +
                        "     涵蓋基本成功路徑、選填參數組合、以及不同的業務成功情境\n" +
                        "  ✅ 5 個 4xx 系列（反向/邊界案例）：\n" +
                        "     涵蓋參數型態錯誤、缺失必填項、邊界值越界、邏輯衝突\n\n" +
                        "❌ 禁止只生成正向就停止，每個有參數的端點都必須同時有 2xx 和 4xx 案例，各至少 5 個\n" +
                        "❌ 禁止針對同一端點的同一參數機械式重複生成相似案例\n" +
                        "5xx 負向只在有充分理由相信伺服器會崩潰時才生成，大多數端點不需要。\n\n" +

                        "═══ 【關鍵規則】Examples 的值必須是合法的測試輸入，不能是狀態碼 ═══\n\n" +
                        "Examples 表格的值必須是你要傳給 API 的參數值，例如：\n" +
                        "  ✅ | itemId    |   → 1001, 2002, 3003（傳給路徑的資源 ID）\n" +
                        "  ❌ | itemId    |   → 500, 502, 503（這些是 HTTP 狀態碼，不是資源 ID！）\n" +
                        "  ❌ | itemId    |   → 400, 401, 404（這些是 HTTP 狀態碼，不是資源 ID！）\n" +
                        "禁止把 HTTP 狀態碼（200、400、404、500 等）當作路徑參數值放入 Examples。\n\n" +

                        "═══ STEP 1：哪些值可以放 4xx 負向（嚴格限定）═══\n\n" +
                        "只有同時符合以下兩個條件才放 4xx 負向：\n" +
                        "  條件 A：Swagger 明確定義了約束（enum / minimum / maximum / required: true）\n" +
                        "  條件 B：測試值明確違反該約束\n\n" +
                        "4xx 負向範例（必須符合 A+B）：\n" +
                        "  path 參數 required + enum [US, DE, JP] → 傳入 XX、999 → 4xx 負向 ✅\n" +
                        "  path 參數 required + minimum=1, maximum=9999 → 傳入 99999 → 4xx 負向 ✅\n" +
                        "  path 參數 required + type: integer → 傳入 abcd → 4xx 負向 ✅\n\n" +
                        "正向範例（不確定一律放正向）：\n" +
                        "  可選 query param（required: false）超出範圍 → 不確定 → 放正向 ✅\n" +
                        "  Swagger 無 enum 的字串參數（type: string only）→ 不確定 → 放正向 ✅\n\n" +
                        "⚠️ 不確定 → 放正向（比放錯負向安全，API 不驗證時仍 200 = 測試通過）\n\n" +

                        "═══ STEP 2：先寫名稱，再依名稱決定斷言 ═══\n\n" +
                        "  4xx 負向 Scenario 名稱含：invalid、negative、error、fail、below、above、not conforming\n" +
                        "  5xx 負向 Scenario 名稱含：server error、5xx\n" +
                        "  正向 Scenario 名稱含：valid、positive、success\n\n" +
                        "  名稱含 invalid → 必須用 ② 4xx 全集，Examples 只放 STEP 1 確認可負向的值\n" +
                        "  名稱含 valid → 必須用 ① 正向全集，Examples 放確認有效的值\n" +
                        "  名稱含 server error → 必須用 ③ 5xx 全集（僅在明確有 5xx 情境時才生成）\n\n" +

                        "═══ Examples 值的強制規定（適用所有 API）═══\n\n" +
                        "✅ Examples 值必須是純英文字母/數字字串，可以組成合法的 URL path segment\n" +
                        "❌ 禁止：''（空字串）、!@#$%（特殊符號）、任何 JS 運算式\n" +
                        "❌ 禁止：單引號包裹的值（'hound' 應寫為 hound）\n" +
                        "❌ 禁止：把 HTTP 狀態碼當作測試輸入值（500、502、503、400、404 等）\n" +
                        "✅ 超長字串直接拼英文：averylongstringexceedingnormallimitfortest\n\n" +

                        "═══ 範例（可用於任何 API，不限特定服務）═══\n\n" +
                        "✅ 固定路徑端點（無參數）— 只有一個正向 Scenario：\n" +
                        "  Scenario: List all resources with valid request\n" +
                        "    Given path '/resources/list/all'\n" +
                        "    When method get\n" +
                        "    Then match [200, 201, 202, 204] contains responseStatus\n\n" +
                        "✅ 有路徑參數端點 — 正向 Outline：\n" +
                        "  Scenario Outline: Get resource with valid inputs\n" +
                        "    Given path '/api/v1/<resource>'\n" +
                        "    When method get\n" +
                        "    Then match [200, 201, 202, 204] contains responseStatus\n" +
                        "    Examples:\n" +
                        "      | resource |\n" +
                        "      | value1   |\n" +
                        "      | value2   |\n\n" +
                        "✅ 有路徑參數端點 — 4xx 負向 Outline：\n" +
                        "  Scenario Outline: Get resource with invalid inputs\n" +
                        "    Given path '/api/v1/<resource>'\n" +
                        "    When method get\n" +
                        "    Then match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus\n" +
                        "    Examples:\n" +
                        "      | resource |\n" +
                        "      | invalid1 |\n" +
                        "      | invalid2 |\n\n" +
                        "===============================================================\n\n" +


                        "═══ 【格式規則】Karate 語法必須完全正確，否則執行時會 ReferenceError ═══\n\n" +
                        "① Scenario Outline path 步驟中的參數佔位符必須用 <param> 內嵌在字串中：\n" +
                        "  ✅ 正確：Given path '/api/v1/items/<itemId>'\n" +
                        "  ✅ 正確：Given path '/api/v1/orders/<orderId>/items/<itemId>'\n" +
                        "  ❌ 錯誤：Given path '/api/v1/items', itemId   ← 逗號分隔方式不用\n" +
                        "  ❌ 錯誤：Given path '/api/v1/items' + itemId  ← 禁止字串串接\n" +
                        "  ❌ 錯誤：Given path '/api/v1/items', '<itemId>'  ← 引號包裹佔位符\n\n" +
                        "② param / header 的值若是字串常量，必須加單引號：\n" +
                        "  ✅ 正確：And param status = 'available'\n" +
                        "  ❌ 錯誤：And param status = available           ← 裸字詞會 ReferenceError\n\n" +
                        "③ Examples 表格欄位名稱不加引號，欄位值不加引號：\n" +
                        "  ✅ 正確：| itemId | 1001 |\n" +
                        "  ❌ 錯誤：| 'itemId' | '1001' |\n\n" +
                        "===============================================================\n\n";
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
                        System.out.println("      - " + s.endpointKey + " → " + s.strategy + " | " + s.rationale);
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("   [EP策略] 分析失敗，略過: " + e.getMessage());
        }

        // 注入端點強制覆蓋清單（來自步驟 1 的 regex 分析結果）
        String endpointListPrompt = "";
        if (regexAnalysisResult != null && !regexAnalysisResult.getOperations().isEmpty()) {
            StringBuilder epSb = new StringBuilder();
            epSb.append("═══ 【強制覆蓋清單】以下每個端點都必須出現在生成的 Karate 腳本中 ═══\n\n");
            epSb.append("你必須為下列每個端點生成 Scenario，不得遺漏任何一個：\n");
            for (ApiOperationExtractor.ApiOperation op : regexAnalysisResult.getOperations()) {
                epSb.append("  - ").append(op.toString()).append("\n");
            }
            epSb.append("\n生成完畢後請自我檢查：每個「有參數」的端點是否都有對應的 2xx 和 4xx Scenario？" +
                    "完全無參數的端點是否都只有 1 個正向 Scenario（沒有多個重複、沒有 4xx）？\n\n");
            endpointListPrompt = epSb.toString();
            System.out.println("   [端點清單] 注入 " + regexAnalysisResult.getOperations().size() + " 個端點至 prompt");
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
        Matcher m = Pattern.compile("```(?:karate|feature)\\s*\\n(.*?)```",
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
            for (int i = 0; i < lines.length; i++) {
                if (VALID_KARATE_LINE.matcher(lines[i]).find()) { valid.add(lines[i]); continue; }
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

    private void saveContentWithMetadata(String content, List<FileData> fileDataList,
                                         String customPrompt, String verificationMode) {
        System.out.println("\n[SAVE] Pre-save processing...");
        String extracted = extractKarateFromLlmResponse(content);
        if (extracted.isEmpty()) extracted = content;

        // Fix 1: quote param placeholder values (prevent JS subtraction errors)
        extracted = quoteParamPlaceholders(extracted);
        // Fix 2: invalid-input scenarios must use 4xx, not 5xx
        extracted = fixClientInputAssertions(extracted);
        // Fix 3: correct reversed name-assertion pairs
        extracted = fixNameAssertionMismatch(extracted);
        // Fix A: correct year column containing YYYY-MM-DD / YYYY-MM
        extracted = fixYearColumnFormat(extracted);
        // Fix B: remove Scenarios whose path does not exist in the Swagger spec
        String swaggerForSave = extractSwaggerContent(fileDataList, true);
        // v7.6 新增：存檔前第二道防線，補上仍然缺少 Given path 的 Scenario（避免中途修正把 path 弄丟）
        extracted = ensureScenarioPathsExist(extracted, swaggerForSave);
        extracted = removeNonExistentEndpointScenarios(extracted, swaggerForSave);

        // Order matters:
        //   1. deduplicateAndValidateScenarios
        //   2. KarateScriptFixer  (may expand partial 4xx lists into mixed full set)
        //   3. splitMixedStatusAssertions  (MUST run after Fixer)
        extracted = deduplicateAndValidateScenarios(extracted);

        KarateScriptFixer.FixResult fr = scriptFixer.fixKarateScript(extracted);
        String afterFixer = fr.isSuccess() ? fr.getFixedContent() : extracted;
        if (fr.isSuccess() && fr.getFixCount() > 0) {
            System.out.println("[SAVE] Fixer applied: " + fr.getFixCount() + " fix(es)");
            fr.getAppliedFixes().stream().limit(10)
                    .forEach(f -> System.out.println("       - " + f));
        }

        String afterSplit = splitMixedStatusAssertions(afterFixer);

        // Fix C: annotate # API_BUG on invalid-input scenarios returning 5xx
        //        (runs after deterministic assertion fix has already changed assertions to 5xx)
        HttpProbeValidator.ProbeReport saveProbeReport = httpProbeValidator.probe(afterSplit);
        List<HttpProbeValidator.ProbeResult> saveMismatches = saveProbeReport.mismatches.stream()
                .filter(r -> r.url == null || (!r.url.contains("<") && !r.url.contains("''")))
                .collect(java.util.stream.Collectors.toList());
        String finalContent = annotateApiBugScenarios(afterSplit, saveMismatches);

        System.out.println("[SAVE] Writing file...");
        saveKarateFileDirectly(finalContent, customPrompt);
    }

    private void saveKarateFileDirectly(String content, String customPrompt) {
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
            filename = filename + "_" + ts + ".feature";
            Path outputDir  = Paths.get(karateSaver.getConfig().getOutputDirectory());
            if (!Files.exists(outputDir)) Files.createDirectories(outputDir);
            Path outputPath = outputDir.resolve(filename);
            Files.writeString(outputPath, content, StandardCharsets.UTF_8);
            System.out.println("    " + filename + " 已保存至：" + outputPath +
                    " (" + Files.size(outputPath) + " bytes)");
        } catch (Exception e) {
            System.err.println(" 保存檔案失敗: " + e.getMessage());
        }
    }

    /**
     * 讀取 output/karate/ 目錄下最新產出的 .feature 檔案內容，
     * 供覆蓋率分析使用（確保分析的是實際寫入磁碟的最終版本）。
     */
    private String readLatestKarateOutput() {
        try {
            Path outputDir = Paths.get(karateSaver.getConfig().getOutputDirectory());
            if (!Files.exists(outputDir)) return null;
            return Files.list(outputDir)
                    .filter(p -> p.toString().endsWith(".feature"))
                    .max(java.util.Comparator.comparingLong(p -> {
                        try { return Files.getLastModifiedTime(p).toMillis(); }
                        catch (Exception ex) { return 0L; }
                    }))
                    .map(p -> {
                        try { return Files.readString(p, StandardCharsets.UTF_8); }
                        catch (Exception ex) { return null; }
                    })
                    .orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    private void displayCompletionSummary(long totalTime, String customPrompt,
                                          String verificationMode,
                                          KarateCoverageReporter.CoverageReport coverageReport) {
        System.out.println("\n" + "=".repeat(80));
        System.out.println(" 處理完成！");
        System.out.println("    總耗時    : " + totalTime + " ms");
        System.out.println("    檔案保存位置: " + karateSaver.getConfig().getOutputDirectory() + "/");
        System.out.println("    驗證模式  : " + verificationMode.toUpperCase());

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
                System.out.println("    ✅ 已覆蓋端點：");
                for (String ep : coverageReport.coveredEndpoints) {
                    System.out.println("       ✔  " + ep);
                }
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
     * in the enriched prompt (e.g. /breeds/list/all for dog breeds).
     *
     * Looks for any URL path segment containing "list", "all", or "enum" in the
     * enriched prompt. If found and the path has no parameters, sends a GET request
     * and returns the response body as an injection string for the regen prompt.
     *
     * Returns empty string if no suitable endpoint is found or the request fails.
     */
    private String fetchApiValues(String enrichedPrompt, String serverBaseUrl) {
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
    // Stage 2：推送 Scenario 勾選清單到前端
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 把 HTTP 探測結果轉成前端可渲染的 Scenario 清單 JSON，
     * 推送到 CHECKLIST_MESSAGE_STORE，前端輪詢 /checklist/{sessionId} 取得。
     *
     * JSON 格式（陣列）：
     *   [ { "name": "Scenario名稱", "pass": true/false, "issue": "錯誤說明（僅 fail 有）" }, ... ]
     *
     * ✅ 過濾規則（避免產生無意義的測試）：
     *   - URL 含 '' （單引號空字串）→ 跳過，不加入清單（空值不做測試）
     *   - URL 含 '<' （未替換的 path param）→ 標記假陽性
     */
    private void pushChecklistToFrontend(String karateContent,
                                         List<HttpProbeValidator.ProbeResult> realMismatches) {
        if (interactiveValidator == null) return;

        // 收集所有 Scenario 名稱
        List<ScenarioExtractor.Scenario> scenarios = scenarioExtractor.parseScenarios(karateContent);

        // 建立 mismatch 名稱 set（用 scenarioName）
        Map<String, String> failMap = new LinkedHashMap<>();
        for (HttpProbeValidator.ProbeResult r : realMismatches) {
            // ✅ 過濾空值測試（URL 含 ''）
            if (r.url != null && r.url.contains("''")) continue;
            if (r.scenarioName != null) {
                failMap.put(r.scenarioName,
                        String.format("[HTTP] %s %s → 斷言 %s，實際 %d",
                                r.method, r.url, r.assertedCodes, r.actualStatusCode));
            }
        }

        // 組合 JSON 字串（手動拼接，避免引入 Jackson 依賴）
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < scenarios.size(); i++) {
            ScenarioExtractor.Scenario s = scenarios.get(i);
            String name  = s.getName();
            boolean pass = !failMap.containsKey(name);
            String issue = pass ? "" : failMap.get(name);

            json.append("{")
                    .append("\"name\":\"").append(escapeJson(name)).append("\",")
                    .append("\"pass\":").append(pass).append(",")
                    .append("\"issue\":\"").append(escapeJson(issue)).append("\"")
                    .append("}");
            if (i < scenarios.size() - 1) json.append(",");
        }
        json.append("]");

        // 推送到 CHECKLIST_MESSAGE_STORE
        String message = "CHECKLIST|" + json;
        interactiveValidator.pushChecklistMessage(execSessionId, message);
        System.out.println(String.format(
                "  [Checklist] 已推送 %d 個 Scenario（%d 失敗）到前端",
                scenarios.size(), failMap.size()));
    }

    /**
     * 等待前端提交勾選結果（最多等 300 秒）。
     * 前端提交後，結果存在 CHECKLIST_SELECTION 訊息中。
     */
    private void waitForChecklistSelection(String sessionId) {
        System.out.println("\n 步驟 P4：等待使用者勾選需要 AI 修復的 Scenario...");
        System.out.println("  [Wait] 等待使用者勾選（最多 300 秒）...");

        long deadline = System.currentTimeMillis() + 300_000L;
        while (System.currentTimeMillis() < deadline) {
            String result = interactiveValidator.pollChecklistAnswer(sessionId);
            if (result != null) {
                System.out.println("  [Checklist] 使用者已勾選，繼續 AI 修復流程");
                return;
            }
            try { Thread.sleep(2000); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        System.out.println("  [Timeout] 使用者未回應，保留預設勾選（所有失敗項目）");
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
        final String N4XX = "match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus";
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
        final String N4XX = "match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus";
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
                                || lastScenarioName.contains("valid input") || lastScenarioName.contains("valid year")
                                || lastScenarioName.contains("valid country") || lastScenarioName.contains("valid request")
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
    // Fix A: Correct year column containing YYYY-MM-DD / YYYY-MM format
    // ════════════════════════════════════════════════════════════════════════

    private String fixYearColumnFormat(String content) {
        if (content == null || content.isEmpty()) return content;
        String[] lines = content.split("\n");
        StringBuilder out = new StringBuilder();
        boolean inExamples = false;
        boolean headerParsed = false;
        List<Integer> yearColIndices = new ArrayList<>();
        int fixed = 0;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.equals("Examples:") || trimmed.startsWith("Examples:")) {
                inExamples = true; headerParsed = false; yearColIndices.clear();
                out.append(line).append("\n"); continue;
            }
            if (inExamples && !trimmed.startsWith("|") && !trimmed.isEmpty()) {
                inExamples = false; headerParsed = false; yearColIndices.clear();
            }
            if (inExamples && trimmed.startsWith("|")) {
                String[] cells = trimmed.split("\\|", -1);
                if (!headerParsed) {
                    headerParsed = true;
                    for (int i = 1; i < cells.length; i++)
                        if (cells[i].trim().equalsIgnoreCase("year")) yearColIndices.add(i);
                    out.append(line).append("\n"); continue;
                }
                if (!yearColIndices.isEmpty()) {
                    String[] mutable = cells.clone();
                    for (int idx : yearColIndices) {
                        if (idx >= mutable.length) continue;
                        String val = mutable[idx].trim();
                        if (val.matches("\\d{4}-\\d{2}(-\\d{2})?")) {
                            String fixedYear = val.substring(0, 4);
                            mutable[idx] = " " + fixedYear + " ";
                            fixed++;
                            System.out.println("[YEAR-FIX] '" + val + "' -> '" + fixedYear + "'");
                        }
                    }
                    String indent = line.substring(0, line.length() - line.stripLeading().length());
                    out.append(indent).append(String.join("|", mutable).trim()).append("\n");
                    continue;
                }
            }
            out.append(line).append("\n");
        }
        if (fixed > 0) System.out.println("[YEAR-FIX] Fixed " + fixed + " year column value(s)");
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

    // ════════════════════════════════════════════════════════════════════════
    // Fix B: Remove Scenarios whose path does not exist in the Swagger spec
    // ════════════════════════════════════════════════════════════════════════

    private String removeNonExistentEndpointScenarios(String content, String swaggerContent) {
        if (content == null || content.isEmpty()) return content;
        if (swaggerContent == null || swaggerContent.isEmpty()) {
            System.out.println("[PATH-VALID] No Swagger - skipping endpoint validation");
            return content;
        }
        Set<String> swaggerPaths = extractSwaggerPaths(swaggerContent);
        if (swaggerPaths.isEmpty()) {
            System.out.println("[PATH-VALID] Could not parse Swagger paths - skipping");
            return content;
        }
        System.out.println("[PATH-VALID] Valid Swagger paths: " + swaggerPaths.size());
        swaggerPaths.forEach(p -> System.out.println("             • " + p));

        String[] lines = content.split("\n");
        StringBuilder out = new StringBuilder();
        List<String> scenarioBuf = new ArrayList<>();
        boolean inScenario = false, skipThis = false;
        int removed = 0;

        for (String line : lines) {
            String trimmed = line.trim();
            boolean isStart = trimmed.startsWith("Scenario:") || trimmed.startsWith("Scenario Outline:")
                    || trimmed.matches("#\\d+");
            if (isStart) {
                if (inScenario) {
                    if (!skipThis) scenarioBuf.forEach(l -> out.append(l).append("\n"));
                    else removed++;
                    scenarioBuf.clear();
                }
                inScenario = true; skipThis = false;
                scenarioBuf.add(line); continue;
            }
            if (!inScenario) { out.append(line).append("\n"); continue; }
            if (!skipThis && trimmed.startsWith("Given path")) {
                Matcher pm = Pattern.compile("path\\s+'([^']+)'").matcher(trimmed);
                if (!pm.find()) pm = Pattern.compile("path\\s+\"([^\"]+)\"").matcher(trimmed);
                if (pm.find()) {
                    String scenarioPath = pm.group(1);
                    String normalised = scenarioPath
                            .replaceAll("<[^>]+>", "{param}").replaceAll("\\{[^}]+\\}", "{param}");
                    boolean matched = swaggerPaths.stream().anyMatch(sp -> {
                        String normSp = sp.replaceAll("\\{[^}]+\\}", "{param}");
                        return normSp.equalsIgnoreCase(normalised);
                    });
                    if (!matched) {
                        skipThis = true;
                        System.out.println("[PATH-VALID] Removing non-existent endpoint: " + scenarioPath);
                    }
                }
            }
            scenarioBuf.add(line);
        }
        if (inScenario && !scenarioBuf.isEmpty()) {
            if (!skipThis) scenarioBuf.forEach(l -> out.append(l).append("\n"));
            else removed++;
        }
        if (removed > 0) System.out.println("[PATH-VALID] Removed " + removed + " scenario(s) with non-existent paths");
        return out.toString();
    }

    private Set<String> extractSwaggerPaths(String swagger) {
        Set<String> paths = new LinkedHashSet<>();
        if (swagger == null || swagger.isEmpty()) return paths;

        // ── JSON 格式：找到 "paths" 的值物件，然後逐一抓路徑 key ──────────────
        // 使用更寬鬆的正則，允許 paths block 內有巢狀 {}
        try {
            int pathsIdx = swagger.indexOf("\"paths\"");
            if (pathsIdx < 0) pathsIdx = swagger.indexOf("'paths'");
            if (pathsIdx >= 0) {
                int braceStart = swagger.indexOf('{', pathsIdx);
                if (braceStart >= 0) {
                    int depth = 0;
                    int braceEnd = braceStart;
                    for (int i = braceStart; i < swagger.length(); i++) {
                        if (swagger.charAt(i) == '{') depth++;
                        else if (swagger.charAt(i) == '}') {
                            depth--;
                            if (depth == 0) { braceEnd = i; break; }
                        }
                    }
                    String block = swagger.substring(braceStart, braceEnd + 1);
                    Matcher pathKey = Pattern.compile("\"(/[^\"]+)\"\\s*:").matcher(block);
                    while (pathKey.find()) {
                        String p = pathKey.group(1);
                        // 排除非路徑的 key（如 description, summary 等）
                        if (p.startsWith("/") && !p.contains("://")) paths.add(p);
                    }
                }
            }
        } catch (Exception ignored) {}

        // ── YAML 格式 fallback ──────────────────────────────────────────────
        if (paths.isEmpty()) {
            boolean afterPaths = false;
            for (String line : swagger.split("\n")) {
                String trimmed = line.trim();
                if (trimmed.equals("paths:")) { afterPaths = true; continue; }
                if (!afterPaths) continue;
                // YAML path key 是以 2 個空格縮排的 /xxx: 格式
                Matcher m = Pattern.compile("^  (/[^:\s]+)\\s*:").matcher(line);
                if (m.find()) paths.add(m.group(1));
                else if (!trimmed.isEmpty() && !trimmed.startsWith("/") && !trimmed.startsWith("#")
                        && line.matches("^[a-zA-Z].*")) break;
            }
        }

        return paths;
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

    // ════════════════════════════════════════════════════════════════════════
    // 保存前：分離混合斷言（4xx 和 5xx 必須在不同 Scenario）
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 掃描腳本中所有 match [...] contains responseStatus 斷言，
     * 若發現 4xx 和 5xx 混在同一個清單，強制改為純 4xx 全集。
     *
     * 規則：
     *   包含 4xx 且包含 5xx → 看 Scenario 名稱：
     *     含 server/5xx → 改為 5xx 全集
     *     其他         → 改為 4xx 全集（4xx 是更常見的負向）
     *   只包含 4xx    → 統一為 4xx 全集
     *   只包含 5xx    → 統一為 5xx 全集
     *   包含 2xx      → 正向全集
     */
    private String splitMixedStatusAssertions(String content) {
        if (content == null || content.isEmpty()) return content;

        final String POS  = "match [200, 201, 202, 204] contains responseStatus";
        final String N4XX = "match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus";
        final String N5XX = "match [500, 502, 503] contains responseStatus";
        // 需要被替換的混合全集（上一版錯誤產生的）
        final String MIXED_OLD = "match [400, 401, 402, 403, 404, 405, 409, 422, 429, 500, 503] contains responseStatus";

        String[] lines = content.split("\n");
        StringBuilder out = new StringBuilder();
        String lastScenarioName = "";
        int fixed = 0;

        for (String line : lines) {
            String trimmed = line.trim();

            // 追蹤最近的 Scenario 名稱
            if (trimmed.startsWith("Scenario")) {
                lastScenarioName = trimmed.toLowerCase();
            }

            // 找到 match [...] contains responseStatus
            if (trimmed.contains("match") && trimmed.contains("contains responseStatus")) {

                // 舊版混合全集 → 依 Scenario 名稱決定
                if (line.contains(MIXED_OLD.replace("match ", ""))) {
                    String replacement;
                    if (lastScenarioName.contains("server") || lastScenarioName.contains("5xx")) {
                        replacement = N5XX;
                    } else {
                        replacement = N4XX;
                    }
                    String indent = line.substring(0, line.length() - line.stripLeading().length());
                    out.append(indent).append("Then ").append(replacement).append("\n");
                    fixed++;
                    System.out.println("  [SplitFix] 混合斷言 → " +
                            (replacement.equals(N4XX) ? "4xx" : "5xx") + " 全集");
                    continue;
                }

                // 偵測包含 4xx+5xx 的自訂清單（非標準全集）
                java.util.regex.Matcher m = Pattern.compile(
                        "match\\s*\\[([^\\]]+)\\]\\s*contains\\s*responseStatus"
                ).matcher(trimmed);

                if (m.find()) {
                    String codes = m.group(1);
                    boolean has4xx = codes.matches(".*\\b[4][0-9][0-9]\\b.*");
                    boolean has5xx = codes.matches(".*\\b[5][0-9][0-9]\\b.*");
                    boolean has2xx = codes.matches(".*\\b[2][0-9][0-9]\\b.*");

                    String replacement = null;
                    if (has2xx && !has4xx && !has5xx) {
                        replacement = POS;
                    } else if (has4xx && has5xx) {
                        // 混合：依 Scenario 名稱決定
                        if (lastScenarioName.contains("server") || lastScenarioName.contains("5xx")) {
                            replacement = N5XX;
                        } else {
                            replacement = N4XX;
                        }
                    } else if (has4xx) {
                        replacement = N4XX;
                    } else if (has5xx) {
                        replacement = N5XX;
                    }

                    if (replacement != null) {
                        String full = "Then " + replacement;
                        // 比對是否已經是正確的全集
                        if (!trimmed.endsWith(replacement)) {
                            String indent = line.substring(0, line.length() - line.stripLeading().length());
                            out.append(indent).append(full).append("\n");
                            fixed++;
                            continue;
                        }
                    }
                }
            }

            out.append(line).append("\n");
        }

        if (fixed > 0) {
            System.out.println(String.format("  [SplitFix] 已分離 %d 個混合斷言", fixed));
        }
        return out.toString();
    }

    /**
     * 後處理：移除重複端點的 Scenario，並清除 Examples 裡的 HTTP 狀態碼值。
     *
     * 解決的問題：
     *   1. 同一個 path（無路徑參數）出現多個 Scenario（例如一正一「5xx」）
     *      → 無路徑參數的端點只保留一個正向 Scenario，刪除所有負向
     *   2. Examples 表格裡的值是 HTTP 狀態碼（500、502、503、400 等）
     *      → LLM 誤把斷言碼當作參數值，整行刪除
     */
    private String deduplicateAndValidateScenarios(String content) {
        if (content == null || content.isEmpty()) return content;

        java.util.regex.Pattern statusCodePat =
                java.util.regex.Pattern.compile(
                        "^\\|\\s*(200|201|202|204|400|401|403|404|405|422|429|500|502|503)\\s*\\|$");

        String[] lines = content.split("\n");
        StringBuilder out = new StringBuilder();

        // 有參數路徑：positive 最多 10 個 Outline，4xx 最多 5 個，5xx 最多 2 個
        // 固定路徑：允許最多 1 個 positive Scenario，禁止負向
        Map<String, Set<String>> seenPathTypes      = new LinkedHashMap<>();
        Map<String, Integer>     fixedPathPosCounts = new LinkedHashMap<>();

        boolean inScenario   = false;
        boolean skipScenario = false;
        boolean inExamples   = false;
        boolean hasPathParam = false;
        String  currentPath  = "";
        String  currentType  = "positive";
        List<String> scenarioBuf = new ArrayList<>();

        int removedScenarios = 0, removedStatusRows = 0;

        for (String line : lines) {
            String trimmed = line.trim();

            boolean isScenarioStart = trimmed.startsWith("Scenario:")
                    || trimmed.startsWith("Scenario Outline:")
                    || trimmed.matches("#\\d+");

            if (isScenarioStart) {
                if (!scenarioBuf.isEmpty()) {
                    if (!skipScenario) scenarioBuf.forEach(l -> out.append(l).append("\n"));
                    else removedScenarios++;
                    scenarioBuf.clear();
                }
                inScenario   = true;
                skipScenario = false;
                inExamples   = false;
                hasPathParam = false;
                currentPath  = "";
                currentType  = "positive";

                // 從名稱預判類型
                if (trimmed.startsWith("Scenario")) {
                    String lower = trimmed.toLowerCase();
                    if (lower.contains("server error") || lower.contains("5xx"))
                        currentType = "5xx";
                    else if (lower.contains("invalid") || lower.contains("error") ||
                            lower.contains("negative") || lower.contains("fail"))
                        currentType = "4xx";
                }
                scenarioBuf.add(line);
                continue;
            }

            if (!inScenario) {
                out.append(line).append("\n");
                continue;
            }

            // 偵測路徑
            if (trimmed.startsWith("Given path") && currentPath.isEmpty()) {
                java.util.regex.Matcher pm =
                        java.util.regex.Pattern.compile("path\\s+'([^']+)'").matcher(trimmed);
                if (!pm.find())
                    pm = java.util.regex.Pattern.compile("path\\s+\"([^\"]+)\"").matcher(trimmed);
                if (pm.find()) {
                    currentPath  = pm.group(1);
                    hasPathParam = currentPath.contains("{") || currentPath.contains("<");
                }
            }

            // 以斷言為準偵測類型
            if (trimmed.contains("match") && trimmed.contains("contains responseStatus")) {
                if (trimmed.contains("200") || trimmed.contains("201") || trimmed.contains("204"))
                    currentType = "positive";
                else if (trimmed.contains("500") || trimmed.contains("502") || trimmed.contains("503"))
                    currentType = "5xx";
                else
                    currentType = "4xx";
            }

            // Examples 狀態碼行過濾
            if (trimmed.equals("Examples:") || trimmed.startsWith("Examples:"))
                inExamples = true;
            if (inExamples && trimmed.startsWith("|") && statusCodePat.matcher(trimmed).matches()) {
                removedStatusRows++;
                continue;
            }

            // 去重判斷
            if (!skipScenario && !currentPath.isEmpty()) {
                if (!hasPathParam) {
                    // 固定路徑：禁止負向，正向最多 1 個（固定路徑只需一次測試）
                    if (!currentType.equals("positive")) {
                        skipScenario = true;
                        System.out.printf("  [Validate] 固定路徑 '%s' 負向已移除%n", currentPath);
                    } else {
                        int cnt = fixedPathPosCounts.getOrDefault(currentPath, 0);
                        if (cnt >= 1) {
                            skipScenario = true;
                        } else {
                            fixedPathPosCounts.put(currentPath, cnt + 1);
                        }
                    }
                } else {
                    // 有參數路徑：positive 最多 10 個，4xx 最多 5 個，5xx 最多 2 個
                    Set<String> seen = seenPathTypes.computeIfAbsent(currentPath, k -> new LinkedHashSet<>());
                    int maxAllowed = currentType.equals("5xx") ? 2
                            : currentType.equals("4xx") ? 5
                            : 10;  // positive
                    final String capturedType = currentType; // lambda 需要 effectively final
                    long cnt = seen.stream().filter(t -> t.startsWith(capturedType)).count();
                    if (cnt >= maxAllowed) {
                        skipScenario = true;
                        System.out.printf("  [Validate] 重複 '%s' %s Scenario（已有 %d 個）已移除%n",
                                currentPath, currentType, cnt);
                    } else {
                        seen.add(currentType + "_" + cnt);
                    }
                }
            }

            scenarioBuf.add(line);
        }

        if (!scenarioBuf.isEmpty()) {
            if (!skipScenario) scenarioBuf.forEach(l -> out.append(l).append("\n"));
            else removedScenarios++;
        }

        if (removedScenarios > 0 || removedStatusRows > 0)
            System.out.printf("  [Validate] 移除重複/無效 Scenario %d 個；狀態碼行 %d 行%n",
                    removedScenarios, removedStatusRows);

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
    // Examples 清理：移除 JS 表達式、引號值、特殊字元、dummy 行
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 清理 Examples 表格中的無效值：
     *   ① 移除整個含 dummy 欄位的 Scenario Outline（固定路徑不需要參數）
     *   ② 移除含 JS 表達式的行（'#'.repeat(200)、''.padStart(50) 等）
     *   ③ 去掉值周圍的單引號（| 'hound' | → | hound |）
     *   ④ 移除含特殊字元的行（!@#$% 這類無法組成合法 URL）
     *   ⑤ 移除空值行（| '' | 或 | |）
     */
    private String cleanExamplesValues(String content) {
        if (content == null || content.isEmpty()) return content;

        String[] lines = content.split("\n");
        StringBuilder out       = new StringBuilder();
        boolean inDummyOutline  = false;   // 是否在 dummy 欄位的 Outline 裡
        int     outlineDepth    = 0;       // Scenario Outline 的縮排深度
        boolean inExamples      = false;   // 是否在 Examples 表格裡
        boolean headerLine      = false;   // 下一行是否是 header 行（| col |）
        boolean hasDummyHeader  = false;   // 目前 Examples 的 header 是否是 dummy

        List<String> buffer     = new ArrayList<>();  // 緩衝目前的 Scenario Outline
        int removedDummy = 0, removedExpr = 0, removedSpecial = 0, removedEmpty = 0, removedQuote = 0;

        // 兩遍處理：第一遍先標記 dummy Outline，第二遍做值清理
        // 簡化：直接逐行處理

        for (String line : lines) {
            String trimmed = line.trim();

            // 偵測 Scenario Outline 開始
            if (trimmed.startsWith("Scenario Outline:") || trimmed.startsWith("Scenario:")) {
                inExamples     = false;
                headerLine     = false;
                hasDummyHeader = false;
                inDummyOutline = false;
            }

            // 偵測 Examples: 開始
            if (trimmed.equals("Examples:") || trimmed.startsWith("Examples:")) {
                inExamples = true;
                headerLine = true;  // 下一行是 header
                out.append(line).append("\n");
                continue;
            }

            // 在 Examples 裡
            if (inExamples && trimmed.startsWith("|")) {
                if (headerLine) {
                    // header 行
                    headerLine = false;
                    // 檢查是否是 dummy 欄位
                    String headerContent = trimmed.replaceAll("\\|", "").trim().toLowerCase();
                    hasDummyHeader = headerContent.equals("dummy") || headerContent.isEmpty();
                    if (hasDummyHeader) {
                        // 找到 dummy header，把 out 最後幾行（這個 Outline）標記為要移除
                        // 簡單做法：直接跳過這個 Examples 整塊（不輸出）
                        // 先輸出 header（後面資料行跳過）
                        removedDummy++;
                        // 不輸出 dummy header 行，設旗標讓後面的資料行也跳過
                        out.append(line).append("\n");  // 保留 header
                        continue;
                    }
                    out.append(line).append("\n");
                    continue;
                }

                // 資料行：hasDummyHeader → 跳過（dummy 列無意義）
                if (hasDummyHeader) {
                    removedDummy++;
                    continue;
                }

                // ✅ 清理各種問題值
                String cleaned = cleanExamplesRow(trimmed);
                if (cleaned == null) {
                    // 整行移除
                    removedExpr++;
                    continue;
                }
                if (!cleaned.equals(trimmed)) {
                    removedQuote++;
                    // 保留縮排
                    String indent = line.substring(0, line.length() - line.stripLeading().length());
                    out.append(indent).append(cleaned).append("\n");
                } else {
                    out.append(line).append("\n");
                }
                continue;
            }

            // 離開 Examples 區（非 | 開頭且非空行）
            if (inExamples && !trimmed.startsWith("|") && !trimmed.isEmpty()) {
                inExamples     = false;
                hasDummyHeader = false;
                headerLine     = false;
            }

            out.append(line).append("\n");
        }

        int total = removedDummy + removedExpr + removedSpecial + removedEmpty + removedQuote;
        if (total > 0) {
            System.out.println(String.format(
                    "  [ExamplesCleaner] 清理完成：dummy=%d  JS表達式=%d  引號=%d",
                    removedDummy, removedExpr, removedQuote));
        }

        return out.toString();
    }

    /**
     * 清理單一 Examples 資料行。
     * 回傳 null 表示整行應移除；
     * 回傳修改後的字串表示已清理；
     * 回傳原字串表示無需修改。
     */
    private String cleanExamplesRow(String row) {
        // 移除 JS 表達式行
        if (row.contains(".repeat(") || row.contains(".padStart(") ||
                row.contains(".padEnd(") || row.contains("=>") ||
                row.matches(".*'[^']*'\\s*\\..*")) {
            return null;
        }

        // 移除 cell 值是純 HTTP 狀態碼的行（LLM 誤把斷言碼當成參數值）
        // 例如 | 500 | / | 502 | / | 503 | / | 404 | / | 200 | 等
        {
            String[] cells = row.split("\\|");
            for (String cell : cells) {
                String val = cell.trim();
                if (val.matches("(200|201|202|204|400|401|403|404|405|422|429|500|502|503)")) {
                    return null;
                }
            }
        }

        // 移除含無法 URL 編碼的特殊字元行（! @ # $ % ^ & * ( ) 等）
        // 但允許連字號 - 和底線 _
        if (row.matches(".*[!@#$%^&*()+={}<>?/\\\\].*")) {
            // 只有當整個 cell 都是特殊字元才移除
            // 用更精確的方式：解析每個 cell
            String[] cells = row.split("\\|");
            for (String cell : cells) {
                String val = cell.trim();
                if (!val.isEmpty() && val.matches("[!@#$%^&*()+={}<>?/\\\\]+")) {
                    return null;
                }
            }
        }

        // 去掉值周圍的單引號：| 'hound' | → | hound |
        // 但保留含單引號的業務值（如 O'Brien）
        String cleaned = row.replaceAll("\\|\\s*'([^']*)'\\s*\\|", "| $1 |");
        // 移除空值行：| '' | 或 | | 或只有空格
        if (cleaned.replaceAll("\\|", "").trim().isEmpty()) {
            return null;
        }
        // 移除 | '' | 這種空字串
        if (cleaned.matches(".*\\|\\s*\\|.*") || cleaned.matches("\\|\\s*\\|")) {
            // 只有一個 cell 且為空
            String[] cells = cleaned.split("\\|");
            boolean allEmpty = true;
            for (String c : cells) {
                if (!c.trim().isEmpty()) { allEmpty = false; break; }
            }
            if (allEmpty) return null;
        }

        return cleaned;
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
            String currentContent,
            List<FileData> fileDataList,
            String mergedPrompt) {

        String swaggerContent = extractSwaggerContent(fileDataList, true);

        // ── 從 Swagger 萃取所有端點清單（用於覆蓋率提示）────────────────────
        List<String> requiredEndpoints = extractEndpointListFromSwagger(swaggerContent);
        String endpointListStr = requiredEndpoints.isEmpty() ? "(無法解析)"
                : requiredEndpoints.stream()
                .map(e -> "  • " + e)
                .collect(Collectors.joining("\n"));

        StringBuilder prompt = new StringBuilder();

        // ── 任務說明（最高優先，放最前面）────────────────────────────────────
        prompt.append("╔══════════════════════════════════════════════════════════════════╗\n");
        prompt.append("║  任務：在現有 Karate 腳本基礎上「增補 Examples」，禁止刪除端點  ║\n");
        prompt.append("╚══════════════════════════════════════════════════════════════════╝\n\n");

        prompt.append("你的任務是【修改並輸出完整腳本】，規則如下：\n");
        prompt.append("  1. 以「現有腳本」為基礎，保留所有 Feature:、Background:、所有 Scenario\n");
        prompt.append("  2. ❌ 絕對禁止刪除任何端點的 Scenario\n");
        prompt.append("  3. ❌ 絕對禁止只輸出部分端點（例如只輸出 2 個 Scenario 就停止）\n");
        prompt.append("  4. 以下端點必須全部出現在輸出中（共 ").append(requiredEndpoints.size()).append(" 個）：\n");
        prompt.append(endpointListStr).append("\n\n");

        prompt.append("  修改內容：\n");
        prompt.append("  ① 有路徑參數的端點（path 含 {}）：\n");
        prompt.append("      正向 Scenario Outline → Examples 必須 ≥10 筆（若現有不足，補充到 10 筆以上）\n");
        prompt.append("      4xx 負向 Scenario Outline → Examples 必須 ≥5 筆（若現有不足，補充到 5 筆以上）\n");
        prompt.append("      若現有腳本只有 1 個正向 Outline，再加 1 個正向 Outline（不同情境）\n");
        prompt.append("      若現有腳本沒有 4xx 負向 Outline，新增 1 個 4xx 負向 Outline\n");
        prompt.append("  ② 固定路徑端點（path 無 {}）：\n");
        prompt.append("      只需 1 個正向 Scenario（非 Outline），保留現有即可，禁止重複生成\n");
        prompt.append("      ❌ 不可為固定路徑端點生成 Scenario Outline 或負向 Scenario\n\n");

        // ── 最高優先規則 ──────────────────────────────────────────────────────
        prompt.append("╔══════════════════════════════════════════════════════════════════╗\n");
        prompt.append("║  強制規則（違反任一條，整個輸出作廢）                          ║\n");
        prompt.append("╚══════════════════════════════════════════════════════════════════╝\n\n");

        prompt.append("【斷言規則】\n");
        prompt.append("正向 Outline     → Then match [200, 201, 202, 204] contains responseStatus\n");
        prompt.append("4xx 負向 Outline → Then match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus\n");
        prompt.append("5xx 負向 Outline → Then match [500, 502, 503] contains responseStatus\n");
        prompt.append("❌ 禁止 Then status 200 / status 400（單一 code）\n");
        prompt.append("❌ 禁止混合 4xx 和 5xx 在同一個 match\n\n");

        prompt.append("【Examples 值的規則】\n");
        prompt.append("✅ 值必須是純英文/數字字串，能組成合法 URL path segment\n");
        prompt.append("✅ 超長無效字串：averylongstringexceedingnormallimitfortest\n");
        prompt.append("❌ 禁止：''（空字串）、單引號包裹的值（'abc'）、JS 表達式、特殊符號 !@#$%\n");
        prompt.append("❌ 禁止：值中含空格（URL path segment 不允許空格）\n\n");

        prompt.append("【路徑格式規則】\n");
        prompt.append("✅ 正確：Given path '/api/v1/items/<itemId>'\n");
        prompt.append("✅ 正確：Given path '/api/v1/orders/<orderId>/items/<itemId>'\n");
        prompt.append("❌ 禁止逗號分隔：Given path '/api/v1/items', itemId\n");
        prompt.append("❌ 禁止字串串接：Given path '/api/v1/items/' + itemId\n\n");

        // ── 使用者等價劃分規則 ────────────────────────────────────────────────
        prompt.append("【使用者確認的等價劃分規則（補充 Examples 時依此生成值）】\n\n");
        prompt.append(mergedPrompt).append("\n\n");

        // ── Swagger 規格（供參考，不截略路徑部分）────────────────────────────
        if (!swaggerContent.isEmpty()) {
            // 只送 paths 區段，避免 token 過多
            String pathsSection = extractPathsSectionFromSwagger(swaggerContent);
            String snippet = pathsSection.isEmpty()
                    ? (swaggerContent.length() > 3000 ? swaggerContent.substring(0, 3000) + "\n...(截略)" : swaggerContent)
                    : pathsSection;
            prompt.append("【Swagger paths 規格（所有端點定義）】\n").append(snippet).append("\n\n");
        }

        // ── 現有腳本（完整帶入，作為增補基礎）───────────────────────────────
        // ★ 核心修改：完整帶入 v1.1，不截略，讓 LLM 在此基礎上增補而非重頭生成
        if (currentContent != null && !currentContent.isEmpty()) {
            prompt.append("╔══════════════════════════════════════════════════════════════════╗\n");
            prompt.append("║  現有腳本（v1.1，必須保留所有端點，只增補/修正 Examples）       ║\n");
            prompt.append("╚══════════════════════════════════════════════════════════════════╝\n\n");
            prompt.append(currentContent).append("\n\n");
        }

        // ── 輸出指令 ──────────────────────────────────────────────────────────
        prompt.append("╔══════════════════════════════════════════════════════════════════╗\n");
        prompt.append("║  輸出指令                                                       ║\n");
        prompt.append("╚══════════════════════════════════════════════════════════════════╝\n\n");
        prompt.append("請輸出【完整的】修改後 Karate feature 腳本：\n");
        prompt.append("  • 包含 Feature:、Background:、以及所有 ").append(requiredEndpoints.size()).append(" 個端點的 Scenario\n");
        prompt.append("  • 有路徑參數端點：正向 ≥10 筆 Examples，4xx 負向 ≥5 筆 Examples\n");
        prompt.append("  • 固定路徑端點：保留 1 個 Scenario，不重複\n");
        prompt.append("  • 只回傳 Karate feature 腳本，以 ```karate 包覆，不加解釋\n");
        prompt.append("  ❌ 禁止只輸出部分端點就結束\n");
        prompt.append("  ❌ 禁止刪除現有 Scenario\n");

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
    private List<String> extractEndpointListFromSwagger(String swaggerContent) {
        List<String> endpoints = new ArrayList<>();
        if (swaggerContent == null || swaggerContent.isEmpty()) return endpoints;
        // 用 regex 抓 "GET /path" 形式（從 operationId 行往前找 path）
        // 簡單方式：抓 paths 下的所有 path key
        java.util.regex.Pattern pathPat = java.util.regex.Pattern.compile(
                "\"(/[^\"]+)\"\\s*:\\s*\\{[^}]*\"(get|post|put|delete|patch)\"",
                java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.DOTALL);
        java.util.regex.Matcher m = pathPat.matcher(swaggerContent);
        Set<String> seen = new LinkedHashSet<>();
        while (m.find()) {
            String path = m.group(1);
            String method = m.group(2).toUpperCase();
            String ep = method + " " + path;
            if (seen.add(ep)) endpoints.add(ep);
        }
        // 備用：直接用 regexAnalysisResult（Operation Analysis 已做過）
        // getOperations() 回傳 List<ApiOperation>，用 toString() 轉為 "METHOD /path" 字串
        if (endpoints.isEmpty() && regexAnalysisResult != null) {
            regexAnalysisResult.getOperations().forEach(op -> {
                String opStr = op.toString();
                if (seen.add(opStr)) endpoints.add(opStr);
            });
        }
        return endpoints;
    }

    /**
     * 從 Swagger JSON 中萃取 paths 區段的字串（降低送入 LLM 的 token 量）。
     */
    private String extractPathsSectionFromSwagger(String swaggerContent) {
        if (swaggerContent == null || swaggerContent.isEmpty()) return "";
        int pathsIdx = swaggerContent.indexOf("\"paths\"");
        if (pathsIdx < 0) return "";
        // 找到 paths 後，截取到約 4000 字元或到 components 為止
        int end = swaggerContent.indexOf("\"components\"", pathsIdx);
        if (end < 0) end = Math.min(pathsIdx + 4000, swaggerContent.length());
        return swaggerContent.substring(pathsIdx, end);
    }

    /**
     * 檢查哪些必要端點在 regenerated 腳本中缺失。
     * 比對方式：把端點的 path 部分正規化後做字串比對。
     */
    private List<String> checkMissingEndpoints(String script, List<String> requiredEndpoints) {
        List<String> missing = new ArrayList<>();
        for (String ep : requiredEndpoints) {
            // ep 格式: "GET /api/v3/CountryInfo/{countryCode}"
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
        return "\n\n【等價劃分 Examples 生成規則】\n\n" +
                "根據使用者回答，為每個路徑參數建立以下等價類別：\n\n" +
                "正向等價類（放入 valid Outline 的 Examples，斷言用 ① 正向全集）目標 5 筆以上：\n" +
                "  EP1_valid_typical  ：典型合法值（使用者說「可以」的值）\n" +
                "  EP2_valid_min      ：使用者確認的最小合法邊界\n" +
                "  EP3_valid_max      ：使用者確認的最大合法邊界\n" +
                "  EP4_valid_alt1     ：另一個合法的典型值\n" +
                "  EP5_valid_alt2     ：再一個合法值（可為業務上常見值）\n\n" +
                "4xx 負向等價類（放入 invalid Outline 的 Examples，斷言用 ② 4xx 全集）目標 5 筆以上：\n" +
                "  EP6_invalid_above_max  ：超過使用者確認的最大值（純英文超長字串）\n" +
                "  EP7_invalid_not_exist  ：不存在的資源（如 nonexistentitem、invalidname）\n" +
                "  EP8_invalid_wrong_type ：類型錯誤（如數字字串 12345，若參數應為字母）\n" +
                "  EP9_invalid_boundary   ：邊界值越界（剛好超出最大或低於最小）\n" +
                "  EP10_invalid_logic     ：邏輯衝突（如同時違反兩個規則）\n\n" +
                "5xx 負向等價類（放入 server error Outline，斷言用 ③ 5xx 全集）：\n" +
                "  只在使用者明確說「API 可能回 5xx」時才生成此 Outline\n\n" +
                "【路徑格式強制規定 - 等價劃分重新生成時同樣適用】\n" +
                "  ✅ 正確：Given path '/api/v1/items/<itemId>'\n" +
                "  ✅ 正確：Given path '/api/v1/orders/<orderId>/items/<itemId>'\n" +
                "  ❌ 禁止：Given path '/api/v1/items', itemId  ← 逗號分隔\n" +
                "  ❌ 禁止：Given path '/api/v1/items' + itemId  ← 字串串接\n\n" +
                "【Examples 值的強制規定】\n" +
                "  ✅ 所有值必須是純英文/數字字串，可以組成合法 URL path segment\n" +
                "  ✅ 超長字串直接拼英文：averylongstringexceedingnormallimit\n" +
                "  ❌ 禁止：''（空字串）、!@#$%（特殊符號）、任何 JS 運算式\n" +
                "  ❌ 禁止：單引號包裹的值（'abc' 應寫為 abc）\n\n" +
                "若使用者回答「不確定」：\n" +
                "  正向：放 5 個典型合法值（若已取得真實 API 值則優先使用）\n" +
                "  4xx 負向：放 5 個無效值，例如 nonexistentitem、invalidname、12345、toolongstringvalue、wrongformat\n" +
                "  5xx 負向：省略，不生成（不確定就不測）\n\n";
    }


    private void performOperationAnalysis(List<FileData> fileDataList, String customPrompt) {
        System.out.println("[STEP 1] Operation Analysis (regex, no LLM)");
        try {
            regexAnalysisResult = apiOperationExtractor.extractApiOperations(fileDataList);
            System.out.println("         Total operations : " + regexAnalysisResult.getTotalOperations()
                    + "  (" + regexAnalysisResult.getSummary() + ")");
            if (!regexAnalysisResult.getWarnings().isEmpty())
                regexAnalysisResult.getWarnings().forEach(w -> System.out.println("         WARNING: " + w));
            Map<String, Integer> mc = regexAnalysisResult.getMethodCounts();
            if (!mc.isEmpty())
                mc.forEach((method, count) -> System.out.println("         " + method + ": " + count));
            regexAnalysisResult.getOperations().stream().limit(5)
                    .forEach(op -> System.out.println("         - " + op));
            if (regexAnalysisResult.getOperations().size() > 5)
                System.out.println("         ... +" + (regexAnalysisResult.getOperations().size() - 5) + " more");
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
            String content = Files.readString(
                    Paths.get(PROMPT_DIRECTORY, fileName), StandardCharsets.UTF_8).trim();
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
    private static boolean ENV_CHECKED = false;

    private void checkExecutionEnvironment() {
        initializeVerificationServices();
        if (ENV_CHECKED) return;
        ENV_CHECKED = true;
        boolean karateAvailable = new KarateExecutor().isKarateAvailable();
        System.out.println(" 檢查執行環境...");
        System.out.println(karateAvailable
                ? "  Karate DRY_RUN 可用（Stage 1 語法驗證）"
                : " ⚠  Karate DRY_RUN 不可用");
        System.out.println("  Stage 2：SwaggerResponsesAnalyzer + HttpProbeValidator 已就緒");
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