package Karate;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * SwaggerCompletenessChecker v2.0
 *
 * ════════════════════════════════════════════════════════════════════════════
 * v2.0 重構（本次）：
 *
 *   ✅ 任務 1：脫離 interactiveMode 限制
 *      - checkAndEnhance() 現在在所有模式都可直接呼叫（不需要 interactiveMode=true）
 *      - 新增 analyzeOnly() — 純診斷，不等待使用者互動，適合快速預檢
 *      - KarateGeneratorGPT Step 0 改為呼叫 analyzeOnly() → 若有 HIGH 問題才等互動
 *
 *   ✅ 任務 2：結構化問題分類（CompletenessIssue）
 *      - severity: HIGH / MEDIUM / LOW
 *        HIGH   = 缺 response codes / 缺 parameters schema → 影響 LLM 生成品質
 *        MEDIUM = 缺 description / 缺 example → 影響測試覆蓋率
 *        LOW    = 缺 summary / 格式問題 → 可忽略
 *      - category: RESPONSE_CODES / PARAMETERS / SCHEMA / DESCRIPTION / EXAMPLE
 *      - LLM suggestion 欄位：每個問題都附帶 LLM 建議的補充內容
 *
 *   ✅ 任務 3：三種解決選項（方案 A UI）
 *      每個 CompletenessIssue 可被解決的方式：
 *        ACCEPT_LLM   → 使用 LLM 建議的補充內容（issueId → suggestion）
 *        MANUAL_INPUT → 使用者自己輸入（issueId → userInput）
 *        SKIP         → 忽略此問題，仍用原始 Swagger
 *
 *   ✅ 任務 4：Session 狀態機
 *      ANALYZING → PENDING_USER_DECISION → ASKING_QUESTIONS / ENHANCING → COMPLETED / SKIPPED
 *
 * v1.x 設計（保留）：
 *   InteractiveController 的 /swagger-completeness/* 端點格式維持不變
 * ════════════════════════════════════════════════════════════════════════════
 */
public class SwaggerCompletenessChecker {

    // ════════════════════════════════════════════════════════════════════════
    // 常數
    // ════════════════════════════════════════════════════════════════════════

    /** HIGH 嚴重度問題需要人工確認才繼續 */
    private static final int HIGH_ISSUE_THRESHOLD = 1;

    // ════════════════════════════════════════════════════════════════════════
    // 列舉
    // ════════════════════════════════════════════════════════════════════════

    public enum SessionState {
        ANALYZING,              // LLM 正在分析 Swagger
        PENDING_USER_DECISION,  // 已找到問題，等待使用者決定是否補強
        ASKING_QUESTIONS,       // 使用者決定補強，LLM 正在生成問題
        AWAITING_ANSWERS,       // 問題已就緒，等待使用者回答
        ENHANCING,              // 所有回答收到，LLM 正在補強 Swagger
        COMPLETED,              // 補強完成
        SKIPPED                 // 使用者選擇跳過
    }

    public enum IssueResolution {
        ACCEPT_LLM,   // 接受 LLM 建議
        MANUAL_INPUT, // 使用者自行輸入
        SKIP          // 忽略此問題
    }

    // ════════════════════════════════════════════════════════════════════════
    // 資料結構
    // ════════════════════════════════════════════════════════════════════════

    /** 一個完整性問題 */
    public static class CompletenessIssue {
        public final String id;          // "ISS_001"
        public final String category;    // RESPONSE_CODES / PARAMETERS / SCHEMA / DESCRIPTION / EXAMPLE
        public final String location;    // "GET /users/{id}" 或 "POST /orders > requestBody"
        public final String description; // 人類可讀說明
        public final String severity;    // HIGH / MEDIUM / LOW
        public final String suggestion;  // LLM 建議補充的內容（YAML/JSON 片段）

        // 使用者決策（ACCEPT_LLM / MANUAL_INPUT / SKIP）
        public volatile IssueResolution resolution = null;
        public volatile String userInput = null; // MANUAL_INPUT 時使用者的輸入

        public CompletenessIssue(String id, String category, String location,
                                 String description, String severity, String suggestion) {
            this.id          = id;
            this.category    = category;
            this.location    = location;
            this.description = description;
            this.severity    = severity;
            this.suggestion  = suggestion;
        }

        public boolean isResolved() {
            return resolution != null;
        }
    }

    /** 補強問答中的單一問題（用於 ASKING_QUESTIONS → AWAITING_ANSWERS 階段） */
    public static class EnhancementQuestion {
        public final String id;
        public final String question;
        public final String hint;
        public final String relatedIssue; // 關聯的 CompletenessIssue.id
        public final String targetField;
        public final String targetLocation;
        public final String snippetContext; // 給使用者看的上下文（Swagger 片段）
        /**
         * LLM 生成的選項列表（可為空）。
         * 每個 option 格式：{value, label, yamlFragment}
         *   value        — camelCase 選項 key（如 "add400and404"）
         *   label        — 顯示給使用者的文字（如 "補充 400 和 404 回應定義"）
         *   yamlFragment — 選此選項時插入 Swagger 的 YAML 片段
         */
        public final List<EnhancementOption> options;

        public volatile String answer   = null;
        public volatile String freeText = null; // 選了選項同時又填了補充文字時使用

        public EnhancementQuestion(String id, String question, String hint,
                                   String relatedIssue, String targetField,
                                   String targetLocation, String snippetContext) {
            this.id             = id;
            this.question       = question;
            this.hint           = hint;
            this.relatedIssue   = relatedIssue;
            this.targetField    = targetField;
            this.targetLocation = targetLocation;
            this.snippetContext = snippetContext;
            this.options        = new ArrayList<>();
        }

        public EnhancementQuestion(String id, String question, String hint,
                                   String relatedIssue, String targetField,
                                   String targetLocation, String snippetContext,
                                   List<EnhancementOption> options) {
            this(id, question, hint, relatedIssue, targetField, targetLocation, snippetContext);
            if (options != null) this.options.addAll(options);
        }
    }

    /** 補強問題的一個可選選項 */
    public static class EnhancementOption {
        public final String value;        // camelCase key
        public final String label;        // 顯示文字
        public final String yamlFragment; // 選此選項後要合併進 Swagger 的 YAML 片段

        public EnhancementOption(String value, String label, String yamlFragment) {
            this.value        = value;
            this.label        = label;
            this.yamlFragment = yamlFragment;
        }
    }

    /** Session 物件 */
    public static class CompletenessSession {
        public final String sessionId;
        public volatile SessionState state;
        public final List<CompletenessIssue> issues;
        public final List<EnhancementQuestion> questions;
        public volatile String enhancedSwagger = null; // 補強後的 Swagger
        public volatile boolean userDecidedEnhance = false;

        public CompletenessSession(String sessionId) {
            this.sessionId = sessionId;
            this.state     = SessionState.ANALYZING;
            this.issues    = Collections.synchronizedList(new ArrayList<>());
            this.questions = Collections.synchronizedList(new ArrayList<>());
        }

        public synchronized boolean isCompleted() {
            return state == SessionState.COMPLETED || state == SessionState.SKIPPED;
        }

        public synchronized long countHigh() {
            return issues.stream().filter(i -> "HIGH".equals(i.severity)).count();
        }

        public synchronized boolean allIssuesResolved() {
            return issues.stream().allMatch(CompletenessIssue::isResolved);
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // Session 存儲
    // ════════════════════════════════════════════════════════════════════════

    private static final Map<String, CompletenessSession> SESSION_STORE =
            new ConcurrentHashMap<>();

    /** 互動式補強後的 Swagger，供 KarateGeneratorGPT Stage 1.5 完成後取回 */
    private static final Map<String, String> UPDATED_SWAGGER_STORE = new ConcurrentHashMap<>();

    public static void storeUpdatedSwagger(String sessionId, String swagger) {
        UPDATED_SWAGGER_STORE.put(sessionId, swagger);
        // 5 分鐘後自動清除
        new Thread(() -> {
            try { Thread.sleep(300_000); } catch (InterruptedException ignored) {}
            UPDATED_SWAGGER_STORE.remove(sessionId);
        }).start();
    }

    public static String popUpdatedSwagger(String sessionId) {
        return UPDATED_SWAGGER_STORE.remove(sessionId);
    }

    /**
     * Stage 1.5 互動問答的 Swagger 問題。
     * 與 EP 問題共享同一 Q&A session，前綴 id = "SWG1", "SWG2"...
     */
    public static class SwaggerInteractiveQuestion {
        public final String id;           // "SWG1", "SWG2" ...
        public final String text;         // 顯示給使用者的問題
        public final String hint;         // 輔助說明
        public final String issueId;      // 對應的 CompletenessIssue.id
        public final String location;     // "GET /breed/{breed}/images"
        public final String severity;     // HIGH / MEDIUM
        public final List<EnhancementOption> options; // 含 yamlFragment

        public SwaggerInteractiveQuestion(String id, String text, String hint,
                                          String issueId, String location, String severity,
                                          List<EnhancementOption> options) {
            this.id       = id;
            this.text     = text;
            this.hint     = hint;
            this.issueId  = issueId;
            this.location = location;
            this.severity = severity;
            this.options  = options != null ? options : new ArrayList<>();
        }
    }

    public static CompletenessSession getSession(String sessionId) {
        return SESSION_STORE.get(sessionId);
    }

    /**
     * 建立一個立刻 SKIPPED 的假 session。
     * 互動模式下，當 Swagger 完整（無 HIGH 問題）時，前端仍在輪詢 {sessionId}-swagger，
     * 若後端沒有 session 它會等 60 秒才放棄。
     * 呼叫此方法讓前端下一次輪詢就拿到 SKIPPED 狀態，立刻進入 Phase 1 Q&A。
     * Session 30 秒後自動從 store 清除。
     */
    public static void createSkippedSession(String sessionId) {
        CompletenessSession session = new CompletenessSession(sessionId);
        session.state = SessionState.SKIPPED;
        SESSION_STORE.put(sessionId, session);
        new Thread(() -> {
            try { Thread.sleep(30_000); } catch (InterruptedException ignored) {}
            SESSION_STORE.remove(sessionId);
        }).start();
        System.out.println("[SwaggerCheck] 已建立 SKIPPED session（無 HIGH 問題）: " + sessionId);
    }

    // ════════════════════════════════════════════════════════════════════════
    // 靜態 API（供 InteractiveController 呼叫）
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 使用者決定是否補強。
     * enhance=true  → 狀態切到 ASKING_QUESTIONS（後台執行緒繼續生成問題）
     * enhance=false → 狀態切到 SKIPPED
     */
    public static void submitDecision(String sessionId, boolean enhance) {
        CompletenessSession session = SESSION_STORE.get(sessionId);
        if (session == null) return;
        synchronized (session) {
            session.userDecidedEnhance = enhance;
            session.state = enhance ? SessionState.ASKING_QUESTIONS : SessionState.SKIPPED;
            session.notifyAll();
        }
    }

    /** 使用者回答單題 */
    public static void submitAnswer(String sessionId, String questionId, String answer) {
        CompletenessSession session = SESSION_STORE.get(sessionId);
        if (session == null) return;

        // ── 拆解前端格式：selectedOptionValue 或 selectedValue|freeText ──────────────
        // 前端送出格式：
        //   "add404only"           → 選了選項，無補充文字
        //   "add404only|補充說明"   → 選了選項 + 補充文字
        //   "skipThisIssue"        → 跳過
        //   "responses:\n  ..."    → 使用者直接貼 YAML（looksLikeYaml）
        //   "任何自然語言"          → 自由描述
        final String finalAnswer;
        final String freeText;
        if (answer != null && answer.contains("|")) {
            int sep = answer.indexOf("|");
            finalAnswer = answer.substring(0, sep).trim();
            freeText    = answer.substring(sep + 1).trim();
        } else {
            finalAnswer = answer != null ? answer.trim() : "";
            freeText    = "";
        }

        session.questions.stream()
                .filter(q -> q.id.equals(questionId))
                .findFirst()
                .ifPresent(q -> {
                    q.answer   = finalAnswer;
                    q.freeText = freeText.isBlank() ? null : freeText; // ✅ 同時存進 q，供 mergeEnhancement 合併使用
                    // 也同步存入 issue.userInput（向下相容 Method A 路徑）
                    if (!freeText.isBlank()) {
                        session.issues.stream()
                                .filter(i -> i.id.equals(q.relatedIssue))
                                .findFirst()
                                .ifPresent(issue -> issue.userInput = freeText);
                    }
                });

        System.out.printf("[SwaggerCheck] 答案收到 %s = %s%s%n",
                questionId, finalAnswer, freeText.isBlank() ? "" : " (+補充文字)");
        synchronized (session) { session.notifyAll(); }
    }

    /** 使用者強制提交所有答案（即使有空白） */
    public static void submitAllAnswers(String sessionId) {
        CompletenessSession session = SESSION_STORE.get(sessionId);
        if (session == null) return;
        synchronized (session) {
            // 空答案填預設
            session.questions.stream()
                    .filter(q -> q.answer == null || q.answer.isBlank())
                    .forEach(q -> q.answer = "[使用者未回答，依 LLM 建議補充]");
            session.state = SessionState.ENHANCING;
            session.notifyAll();
        }
    }

    /** 使用者跳過補強 */
    public static void skipEnhancement(String sessionId) {
        CompletenessSession session = SESSION_STORE.get(sessionId);
        if (session == null) return;
        synchronized (session) {
            session.state = SessionState.SKIPPED;
            session.notifyAll();
        }
    }

    /**
     * 使用者批次提交每個 issue 的解決方式（方案 A UI 核心入口）。
     *
     * resolutions: { "ISS_001": "ACCEPT_LLM", "ISS_002": "MANUAL_INPUT", "ISS_003": "SKIP" }
     * userInputs:  { "ISS_002": "使用者自行輸入的內容..." }
     */
    public static void submitIssueResolutions(String sessionId,
                                              Map<String, String> resolutions,
                                              Map<String, String> userInputs) {
        CompletenessSession session = SESSION_STORE.get(sessionId);
        if (session == null) return;

        for (CompletenessIssue issue : session.issues) {
            String res = resolutions.get(issue.id);
            if (res == null) continue;
            try {
                issue.resolution = IssueResolution.valueOf(res);
                if (issue.resolution == IssueResolution.MANUAL_INPUT) {
                    issue.userInput = userInputs.getOrDefault(issue.id, "");
                }
            } catch (IllegalArgumentException ignored) {}
        }

        // 所有 issues 都解決後，切到 ENHANCING
        synchronized (session) {
            session.state = SessionState.ENHANCING;
            session.notifyAll();
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 實例
    // ════════════════════════════════════════════════════════════════════════

    private final ChatModel chatModel;

    public SwaggerCompletenessChecker(ChatModel chatModel) {
        this.chatModel = chatModel;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 主要公開方法
    // ════════════════════════════════════════════════════════════════════════

    /**
     * ✅ v2.0 新增：純診斷，不阻塞，不等待使用者互動。
     *
     * 直接呼叫 LLM 分析 Swagger，回傳 CompletenessIssue 清單。
     * 適合在所有模式下（含非互動模式）快速預檢。
     *
     * 呼叫方依照 countHigh() > 0 決定是否需要等待使用者互動。
     */
    public List<CompletenessIssue> analyzeOnly(String swaggerContent) {
        System.out.println("[SwaggerCheck] analyzeOnly 開始...");
        if (swaggerContent == null || swaggerContent.isBlank()) {
            System.out.println("[SwaggerCheck] 無 Swagger 內容，跳過分析");
            return Collections.emptyList();
        }
        try {
            return callLlmForIssues(swaggerContent);
        } catch (Exception e) {
            System.err.println("[SwaggerCheck] analyzeOnly 失敗: " + e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * ✅ v2.1 核心方法：互動模式專用。
     *
     * 時序正確版本：
     *   1. 立刻建立 session（ANALYZING 狀態）→ 前端輪詢不會拿到 NOT_FOUND
     *   2. 呼叫 analyzeOnly() 分析 Swagger
     *   3. 若有 HIGH 問題 → 切到 PENDING_USER_DECISION → 等前端使用者決定
     *   4. 依使用者選擇補強或跳過
     *   5. 回傳補強後的 issues 清單（呼叫方可再透過 getEnhancedSwagger() 取補強內容）
     *
     * @return 分析到的 issues 清單（補強已在 session 中完成，用 getEnhancedSwagger() 取結果）
     */
    public List<CompletenessIssue> analyzeAndWait(String swaggerContent,
                                                  String sessionId,
                                                  int timeoutSec) {
        if (swaggerContent == null || swaggerContent.isBlank()) {
            return Collections.emptyList();
        }

        System.out.println("\n[SwaggerCheck] ═══ Swagger 完整性檢查開始（analyzeAndWait）═══");
        System.out.println("[SwaggerCheck] Session: " + sessionId);

        // ✅ Step 1: 立刻建立 session（ANALYZING），前端輪詢不會 NOT_FOUND
        CompletenessSession session = new CompletenessSession(sessionId);
        SESSION_STORE.put(sessionId, session);

        try {
            // Step 2: 分析
            System.out.println("[SwaggerCheck] 分析 Swagger 完整性...");
            List<CompletenessIssue> issues = callLlmForIssues(swaggerContent);
            session.issues.addAll(issues);

            long highCount = session.countHigh();
            System.out.printf("[SwaggerCheck] 發現 %d 個問題（HIGH: %d）%n", issues.size(), highCount);
            issues.forEach(i -> System.out.printf("   [%s] %s - %s%n",
                    i.severity, i.location, i.description));

            if (issues.isEmpty() || highCount == 0) {
                System.out.println("[SwaggerCheck] ✅ 無 HIGH 問題，直接完成");
                synchronized (session) {
                    session.state = SessionState.COMPLETED;
                    session.enhancedSwagger = swaggerContent;
                }
                return issues;
            }

            // Step 3: 有 HIGH 問題 → 等使用者決定（前端輪詢到 PENDING_USER_DECISION 顯示 UI）
            synchronized (session) { session.state = SessionState.PENDING_USER_DECISION; }
            System.out.println("[SwaggerCheck] 等待使用者決定（最多 " + timeoutSec + " 秒）...");

            boolean decided = waitForState(session, timeoutSec,
                    SessionState.ASKING_QUESTIONS, SessionState.SKIPPED, SessionState.ENHANCING);

            if (!decided) {
                System.out.println("[SwaggerCheck] 逾時，使用原始 Swagger");
                synchronized (session) {
                    session.state = SessionState.SKIPPED;
                    session.enhancedSwagger = swaggerContent;
                }
                return issues;
            }

            // Step 4a: Method A — submitIssueResolutions() → state=ENHANCING
            if (session.state == SessionState.ENHANCING) {
                System.out.println("[SwaggerCheck] Method A：批次解決方案，補強 Swagger...");
                String enhanced = mergeEnhancement(swaggerContent, issues, new ArrayList<>());
                synchronized (session) {
                    session.state = SessionState.COMPLETED;
                    session.enhancedSwagger = enhanced;
                }
                System.out.println("[SwaggerCheck] ✅ Method A 補強完成");
                return issues;
            }

            // Step 4b: Method B — SKIPPED
            if (session.state == SessionState.SKIPPED) {
                System.out.println("[SwaggerCheck] 使用者跳過，使用原始 Swagger");
                session.enhancedSwagger = swaggerContent;
                return issues;
            }

            // Step 4c: Method B — ASKING_QUESTIONS → generate Q&A
            System.out.println("[SwaggerCheck] Method B：生成補強問題...");
            List<EnhancementQuestion> questions = generateEnhancementQuestions(swaggerContent, issues);
            session.questions.addAll(questions);
            synchronized (session) { session.state = SessionState.AWAITING_ANSWERS; }
            System.out.printf("[SwaggerCheck] 生成 %d 個問題，等待回答...%n", questions.size());

            boolean answered = waitForEnhancing(session, timeoutSec);
            if (!answered) {
                questions.stream()
                        .filter(q -> q.answer == null || q.answer.isBlank())
                        .forEach(q -> q.answer = "[未回答，依 LLM 建議]");
            }

            System.out.println("[SwaggerCheck] LLM 合併補強...");
            synchronized (session) { session.state = SessionState.ENHANCING; }
            String enhanced = mergeEnhancement(swaggerContent, issues, questions);
            synchronized (session) {
                session.state = SessionState.COMPLETED;
                session.enhancedSwagger = enhanced;
            }
            System.out.println("[SwaggerCheck] ✅ Method B 補強完成");
            return issues;

        } catch (Exception e) {
            System.err.println("[SwaggerCheck] analyzeAndWait 錯誤: " + e.getMessage());
            synchronized (session) {
                session.state = SessionState.COMPLETED;
                session.enhancedSwagger = swaggerContent;
            }
            return Collections.emptyList();
        } finally {
            new Thread(() -> {
                try { Thread.sleep(60_000); } catch (InterruptedException ignored) {}
                SESSION_STORE.remove(sessionId);
            }).start();
        }
    }

    /**
     * ✅ v2.1：接受外部預分析問題（跳過 Step 1 LLM 呼叫，避免重複分析）。
     *
     * KarateGeneratorGPT 先呼叫 analyzeOnly() 取得 issues，
     * 再呼叫此方法直接進行互動補強，無需第二次 LLM 分析。
     */
    public String checkAndEnhance(String swaggerContent,
                                  List<CompletenessIssue> preAnalyzedIssues,
                                  String sessionId, int timeoutSec) {
        if (swaggerContent == null || swaggerContent.isBlank()) return swaggerContent;

        System.out.println("\n[SwaggerCheck] ═══ Swagger 完整性檢查開始 ═══");
        System.out.println("[SwaggerCheck] Session: " + sessionId + ", timeout: " + timeoutSec + "s");

        // ✅ Fix: 立刻建立 session（ANALYZING 狀態），避免前端輪詢拿到 NOT_FOUND
        CompletenessSession session = new CompletenessSession(sessionId);
        SESSION_STORE.put(sessionId, session);

        // 若沒有預分析 issues（或為空），自動補強或跳過
        if (preAnalyzedIssues == null || preAnalyzedIssues.isEmpty()) {
            session.state = SessionState.COMPLETED;
            session.enhancedSwagger = swaggerContent;
            return swaggerContent;
        }

        try {
            // Step 1 skipped — use pre-analyzed issues from analyzeOnly()
            List<CompletenessIssue> issues = preAnalyzedIssues;
            session.issues.addAll(issues);
            long highCount = session.countHigh();
            System.out.printf("[SwaggerCheck] 發現 %d 個問題（HIGH: %d）%n", issues.size(), highCount);
            issues.forEach(i -> System.out.printf("   [%s] %s - %s%n",
                    i.severity, i.location, i.description));

            if (timeoutSec <= 0) {
                System.out.println("[SwaggerCheck] timeout=0，自動補強（不等使用者）");
                String enhanced = autoEnhance(swaggerContent, issues);
                session.state = SessionState.COMPLETED;
                session.enhancedSwagger = enhanced;
                return enhanced;
            }

            synchronized (session) { session.state = SessionState.PENDING_USER_DECISION; }
            System.out.println("[SwaggerCheck] Step 2: 等待使用者決定（最多 " + timeoutSec + " 秒）...");

            // ✅ Fix Bug 12: also accept ENHANCING — submitIssueResolutions() (Method A UI)
            // jumps directly from PENDING_USER_DECISION → ENHANCING, bypassing ASKING_QUESTIONS.
            // Without ENHANCING in the target set, waitForState() would time out (600 s!) and
            // then overwrite state to SKIPPED, silently discarding the user's resolutions.
            boolean decided = waitForState(session, timeoutSec,
                    SessionState.ASKING_QUESTIONS, SessionState.SKIPPED, SessionState.ENHANCING);

            if (!decided) {
                // True timeout — user never responded
                System.out.println("[SwaggerCheck] 使用者未決定（逾時），使用原始 Swagger");
                synchronized (session) { session.state = SessionState.SKIPPED; }
                return swaggerContent;
            }

            // ── Method A: submitIssueResolutions() already set state=ENHANCING ─────────
            if (session.state == SessionState.ENHANCING) {
                System.out.println("[SwaggerCheck] Step 3 (Method A): 使用者已批次送出解決方案，直接補強...");
                String enhanced = mergeEnhancement(swaggerContent, issues, new ArrayList<>());
                synchronized (session) {
                    session.state = SessionState.COMPLETED;
                    session.enhancedSwagger = enhanced;
                }
                System.out.println("[SwaggerCheck] ✅ Method A 補強完成");
                return enhanced;
            }

            // ── Method B: user chose to enhance interactively (ASKING_QUESTIONS) ────────
            if (session.state == SessionState.SKIPPED) {
                System.out.println("[SwaggerCheck] 使用者選擇跳過，使用原始 Swagger");
                return swaggerContent;
            }

            System.out.println("[SwaggerCheck] Step 3 (Method B): 生成補強問題...");
            List<EnhancementQuestion> questions = generateEnhancementQuestions(swaggerContent, issues);
            session.questions.addAll(questions);
            synchronized (session) { session.state = SessionState.AWAITING_ANSWERS; }
            System.out.printf("[SwaggerCheck] 生成 %d 個補強問題，等待使用者回答...%n", questions.size());

            boolean answered = waitForEnhancing(session, timeoutSec);
            if (!answered) {
                questions.stream()
                        .filter(q -> q.answer == null || q.answer.isBlank())
                        .forEach(q -> q.answer = "[未回答，依 LLM 建議]");
            }

            System.out.println("[SwaggerCheck] Step 5: LLM 合併補強 Swagger...");
            synchronized (session) { session.state = SessionState.ENHANCING; }
            String enhanced = mergeEnhancement(swaggerContent, issues, questions);
            synchronized (session) {
                session.state = SessionState.COMPLETED;
                session.enhancedSwagger = enhanced;
            }
            System.out.println("[SwaggerCheck] ✅ 補強完成");
            return enhanced;

        } catch (Exception e) {
            System.err.println("[SwaggerCheck] 執行錯誤: " + e.getMessage());
            session.state = SessionState.COMPLETED;
            session.enhancedSwagger = swaggerContent;
            return swaggerContent;
        } finally {
            new Thread(() -> {
                try { Thread.sleep(30_000); } catch (InterruptedException ignored) {}
                SESSION_STORE.remove(sessionId);
            }).start();
        }
    }

    /**
     * 完整互動式補強流程（原 v1.x checkAndEnhance 升級版）。
     *
     * 流程：
     *   1. LLM 分析 Swagger，產出 CompletenessIssue 清單
     *   2. 若有問題，建立 Session，等待使用者決定（PENDING_USER_DECISION）
     *   3a. 使用者選擇補強 → LLM 生成補強問題 → 等待使用者回答（AWAITING_ANSWERS）
     *       → LLM 合併回答補強 Swagger → COMPLETED
     *   3b. 使用者跳過 → SKIPPED，回傳原始 Swagger
     *   4. 若無問題，直接回傳原始 Swagger
     *
     * @param swaggerContent 原始 Swagger
     * @param sessionId      與前端對應的 Session ID
     * @param timeoutSec     最長等待秒數（0 = 不等待，僅分析後立即回傳）
     * @return 補強後（或原始）的 Swagger 文件
     */
    public String checkAndEnhance(String swaggerContent, String sessionId, int timeoutSec) {
        if (swaggerContent == null || swaggerContent.isBlank()) {
            System.out.println("[SwaggerCheck] 無 Swagger 內容，跳過");
            return swaggerContent;
        }

        System.out.println("\n[SwaggerCheck] ═══ Swagger 完整性檢查開始 ═══");
        System.out.println("[SwaggerCheck] Session: " + sessionId + ", timeout: " + timeoutSec + "s");

        CompletenessSession session = new CompletenessSession(sessionId);
        SESSION_STORE.put(sessionId, session);

        try {
            // ── Step 1：LLM 分析 ────────────────────────────────────────────
            System.out.println("[SwaggerCheck] Step 1: LLM 分析 Swagger 完整性...");
            List<CompletenessIssue> issues = callLlmForIssues(swaggerContent);
            session.issues.addAll(issues);

            if (issues.isEmpty()) {
                System.out.println("[SwaggerCheck] ✅ Swagger 完整，無需補強");
                session.state = SessionState.COMPLETED;
                session.enhancedSwagger = swaggerContent;
                return swaggerContent;
            }

            long highCount = session.countHigh();
            System.out.printf("[SwaggerCheck] 發現 %d 個問題（HIGH: %d）%n",
                    issues.size(), highCount);
            issues.forEach(i -> System.out.printf("   [%s] %s - %s%n",
                    i.severity, i.location, i.description));

            // 若 timeout = 0，不等使用者，直接 LLM 自動補強
            if (timeoutSec <= 0) {
                System.out.println("[SwaggerCheck] timeout=0，自動補強（不等使用者）");
                String enhanced = autoEnhance(swaggerContent, issues);
                session.state = SessionState.COMPLETED;
                session.enhancedSwagger = enhanced;
                return enhanced;
            }

            // ── Step 2：等待使用者決定 ────────────────────────────────────────
            synchronized (session) {
                session.state = SessionState.PENDING_USER_DECISION;
            }

            System.out.println("[SwaggerCheck] Step 2: 等待使用者決定（最多 "
                    + timeoutSec + " 秒）...");

            // ✅ Fix Bug 12: include ENHANCING — Method A (submitIssueResolutions) jumps
            // directly to ENHANCING without going through ASKING_QUESTIONS.
            boolean decided = waitForState(session, timeoutSec,
                    SessionState.ASKING_QUESTIONS, SessionState.SKIPPED, SessionState.ENHANCING);

            if (!decided) {
                System.out.println("[SwaggerCheck] 使用者未決定（逾時），使用原始 Swagger");
                synchronized (session) { session.state = SessionState.SKIPPED; }
                return swaggerContent;
            }

            // Method A: user submitted resolutions directly → state already ENHANCING
            if (session.state == SessionState.ENHANCING) {
                System.out.println("[SwaggerCheck] Step 3 (Method A): 批次解決方案已送出，直接補強...");
                String enhancedA = mergeEnhancement(swaggerContent, issues, new ArrayList<>());
                synchronized (session) {
                    session.state = SessionState.COMPLETED;
                    session.enhancedSwagger = enhancedA;
                }
                System.out.println("[SwaggerCheck] ✅ Method A 補強完成");
                return enhancedA;
            }

            if (session.state == SessionState.SKIPPED) {
                System.out.println("[SwaggerCheck] 使用者選擇跳過，使用原始 Swagger");
                return swaggerContent;
            }

            // ── Step 3a：使用者選擇補強 → 生成問題 ──────────────────────────
            System.out.println("[SwaggerCheck] Step 3a: 生成補強問題...");
            List<EnhancementQuestion> questions = generateEnhancementQuestions(
                    swaggerContent, issues);
            session.questions.addAll(questions);

            synchronized (session) {
                session.state = SessionState.AWAITING_ANSWERS;
            }

            System.out.printf("[SwaggerCheck] 生成 %d 個補強問題，等待使用者回答...%n",
                    questions.size());

            // ── Step 4：等待所有問題回答完畢 ─────────────────────────────────
            boolean answered = waitForEnhancing(session, timeoutSec);

            if (!answered) {
                // 逾時自動補全未答問題
                questions.stream()
                        .filter(q -> q.answer == null || q.answer.isBlank())
                        .forEach(q -> q.answer = "[未回答，依 LLM 建議]");
            }

            // ── Step 5：LLM 合併補強 ─────────────────────────────────────────
            System.out.println("[SwaggerCheck] Step 5: LLM 合併補強 Swagger...");
            synchronized (session) {
                session.state = SessionState.ENHANCING;
            }

            String enhanced = mergeEnhancement(swaggerContent, issues, questions);

            synchronized (session) {
                session.state     = SessionState.COMPLETED;
                session.enhancedSwagger = enhanced;
            }

            System.out.println("[SwaggerCheck] ✅ 補強完成");
            return enhanced;

        } catch (Exception e) {
            System.err.println("[SwaggerCheck] 執行錯誤: " + e.getMessage());
            session.state = SessionState.COMPLETED;
            session.enhancedSwagger = swaggerContent;
            return swaggerContent;
        } finally {
            // 延遲清除 Session（前端可能還在輪詢最後狀態）
            new Thread(() -> {
                try { Thread.sleep(30_000); } catch (InterruptedException ignored) {}
                SESSION_STORE.remove(sessionId);
            }).start();
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // LLM 呼叫
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 呼叫 LLM 分析 Swagger，回傳結構化問題清單。
     */
    private List<CompletenessIssue> callLlmForIssues(String swaggerContent) {
        String prompt = buildAnalysisPrompt(swaggerContent);
        ChatResponse response = chatModel.call(new Prompt(prompt));
        String raw = response.getResult().getOutput().getText();
        System.out.println("[SwaggerCheck] LLM 分析回應長度: " + raw.length());
        return parseIssues(raw);
    }

    private String buildAnalysisPrompt(String swaggerContent) {
        return """
你是 Swagger/OpenAPI 文件品質分析師。請仔細分析以下 Swagger 文件，找出會影響 Karate 測試腳本生成品質的完整性問題。

【你的任務】
找出讓 LLM 無法生成「完整且正確的 Karate 測試腳本」的缺口。
即使 Swagger 在技術上「可以運作」，只要有下列任一缺口就必須回報。

【強制檢查清單 — 每個 endpoint 都必須逐一過】

1. RESPONSE_CODES（HIGH）— 只要符合以下任一條件就必須回報：
   • 完全沒有 responses 定義
   • 只有 "200"，沒有任何 4xx 定義（400/404/422 等）
   • 回應定義使用 "default" 但沒有具體 status code
   ✅ 合格：有至少一個 2xx AND 至少一個 4xx

2. PARAMETERS（HIGH）— 只要符合以下任一條件就必須回報：
   • path 或 query 參數沒有 schema.type
   • integer 參數沒有 minimum/maximum（LLM 無法推斷合法邊界值）
   • string 參數沒有 format 也沒有 enum（LLM 不知道什麼是合法值）

3. SCHEMA（HIGH）— 只要符合以下任一條件就必須回報：
   • POST/PUT/PATCH requestBody 沒有 schema 或 content
   • 2xx response 的 schema 為空（無法生成 response body 斷言）

4. DESCRIPTION（MEDIUM）— 符合以下條件則回報：
   • endpoint 沒有 description
   • 重要參數（path param 或必填 query param）沒有 description

5. EXAMPLE（MEDIUM）— 符合以下條件則回報：
   • string path 參數沒有 example 也沒有 enum（LLM 要猜合法輸入）
   • response body 沒有 example

【重要規則】
- 不要因為「API 很簡單」就省略問題
- 不要因為「能推斷」就省略問題，能推斷不等於 LLM 不會猜錯
- 每個缺少 4xx response 的 endpoint 都必須單獨列一行
- 只有所有 endpoint 都通過強制檢查清單後，才能輸出 NO_ISSUES

【輸出格式】
每個問題輸出一行，格式嚴格如下（欄位間用 §§ 分隔，共 6 欄）：
ISS_001§§RESPONSE_CODES§§GET /users/{id}§§缺少 404 和 422 response 定義，LLM 無法判斷哪些狀態碼是合法的§§HIGH§§建議補充：\n  '404':\n    description: Resource not found\n  '422':\n    description: Validation error

說明：
  欄1 = issue ID（ISS_001 起，連續編號）
  欄2 = category（RESPONSE_CODES / PARAMETERS / SCHEMA / DESCRIPTION / EXAMPLE）
  欄3 = location（如 "GET /users/{id}" 或 "POST /orders > requestBody"）
  欄4 = description（具體說明缺了什麼、為什麼影響測試生成）
  欄5 = severity（HIGH / MEDIUM / LOW）
  欄6 = suggestion（建議補充的 YAML 片段）

【Swagger 文件】
""" + swaggerContent.substring(0, Math.min(swaggerContent.length(), 8000));
    }

    private List<CompletenessIssue> parseIssues(String raw) {
        List<CompletenessIssue> result = new ArrayList<>();
        if (raw == null || raw.isBlank() || raw.contains("NO_ISSUES")) {
            return result;
        }

        String[] lines = raw.split("\\n");
        int idx = 0;
        for (String line : lines) {
            line = line.trim();
            if (!line.startsWith("ISS_")) continue;
            String[] parts = line.split("§§", 6);
            if (parts.length < 5) continue;

            idx++;
            String id          = parts[0].trim();
            String category    = parts[1].trim();
            String location    = parts[2].trim();
            String description = parts[3].trim();
            String severity    = parts[4].trim().toUpperCase();
            String suggestion  = parts.length >= 6 ? parts[5].trim() : "";

            // 過濾不合法的 severity
            if (!Set.of("HIGH", "MEDIUM", "LOW").contains(severity)) {
                severity = "MEDIUM";
            }

            result.add(new CompletenessIssue(id, category, location,
                    description, severity, suggestion));
        }

        System.out.println("[SwaggerCheck] 解析到 " + result.size() + " 個問題");
        return result;
    }

    /**
     * 為 HIGH/MEDIUM 問題生成互動問題（單次 LLM 呼叫，全部一起生成），
     * 供 Stage 1.5 Q&A 使用。
     * 每題含 2~3 個選項（帶 yamlFragment）+ 強制的「跳過」選項。
     */
    public List<SwaggerInteractiveQuestion> generateInteractiveSwaggerQuestions(
            List<CompletenessIssue> issues, String swaggerContent) {

        // 只處理 HIGH + MEDIUM（LOW 跳過）
        List<CompletenessIssue> targets = issues.stream()
                .filter(i -> "HIGH".equals(i.severity))
                .toList();

        if (targets.isEmpty()) return new ArrayList<>();

        // 取出 swagger 的前 5000 字作為上下文（避免過長）
        String ctx = swaggerContent.length() > 5000
                ? swaggerContent.substring(0, 5000) + "\n... (truncated)"
                : swaggerContent;

        StringBuilder issueSb = new StringBuilder();
        for (int i = 0; i < targets.size(); i++) {
            CompletenessIssue iss = targets.get(i);
            issueSb.append("SWG").append(i + 1).append(" [").append(iss.severity).append("] ")
                    .append(iss.location).append(" — ").append(iss.description).append("\n");
            if (iss.suggestion != null && !iss.suggestion.isBlank()) {
                issueSb.append("  LLM建議: ").append(iss.suggestion.replace("\n", " ")).append("\n");
            }
        }

        String prompt = """
你是 Swagger/OpenAPI 文件補強助理。以下是 Swagger 文件中發現的完整性問題，
請為每個問題生成一道使用者確認問題和 2~3 個選項（含 YAML 片段）。

【絕對禁止事項 — 生成 YAML 片段時必須嚴格遵守】
❌ 禁止修改任何 API 路徑 key
❌ 禁止刪除任何 endpoint 或 HTTP method（get/post 等）
❌ 禁止輸出整個 Swagger 文件或 paths 區塊
✅ 只允許輸出 responses、parameters 欄位內的 description、example、schema 等最小片段

【Swagger 文件片段（上下文）】
""" + ctx + """

【問題清單】
""" + issueSb + """

【輸出格式規則】
1. 每個問題輸出一組區塊：
   QUESTION§§SWGx§§問題文字（說明要補充什麼）§§提示（可以是具體建議）
   OPT§§SWGx§§camelCaseValue§§顯示給使用者的說明§§YAML片段（\\n 代表換行）
   OPT§§SWGx§§camelCaseValue§§顯示給使用者的說明§§YAML片段
   OPT§§SWGx§§skipThisIssue§§跳過此問題（保持原始 Swagger）§§

2. YAML片段規則：
   - 只輸出最小片段（例如只補 responses 的 404/422 定義），不要輸出整個 endpoint
   - 換行用 \\n 表示（不是真正的換行）
   - 例如：      '404':\\n        description: Resource not found\\n      '422':\\n        description: Validation error

3. 每個問題必須有「skipThisIssue」選項（最後一個）

【範例輸出】
QUESTION§§SWG1§§GET /users/{id} 缺少錯誤回應，請確認此 API 的錯誤狀態碼？§§選擇最符合實際行為的選項
OPT§§SWG1§§add404only§§只補 404（資源不存在）§§      '404':\\n        description: Resource not found
OPT§§SWG1§§add400and404§§補 400 + 404（格式錯誤 + 找不到）§§      '400':\\n        description: Bad request\\n      '404':\\n        description: Not found
OPT§§SWG1§§skipThisIssue§§跳過（保持原始）§§

【現在請輸出所有問題，每個 SWGx 一個區塊】
""";

        try {
            System.out.println("[SwaggerCheck] 生成 " + targets.size() + " 個互動問題（單次 LLM 呼叫）...");
            ChatResponse resp = chatModel.call(new Prompt(prompt));
            String raw = resp.getResult().getOutput().getText().trim();
            return parseInteractiveSwaggerQuestions(targets, raw);
        } catch (Exception e) {
            System.err.println("[SwaggerCheck] 互動問題生成失敗: " + e.getMessage());
            return buildFallbackInteractiveQuestions(targets);
        }
    }

    private List<SwaggerInteractiveQuestion> parseInteractiveSwaggerQuestions(
            List<CompletenessIssue> issues, String raw) {

        // 以 QUESTION§§ 為分界切割各題
        Map<String, String> qTexts    = new LinkedHashMap<>();
        Map<String, String> qHints    = new LinkedHashMap<>();
        Map<String, List<EnhancementOption>> qOpts = new LinkedHashMap<>();

        for (String line : raw.split("\n")) {
            line = line.trim();
            if (line.startsWith("QUESTION§§")) {
                String[] p = line.split("§§", 4);
                if (p.length >= 3) {
                    String qid = p[1].trim();
                    qTexts.put(qid, p[2].trim());
                    qHints.put(qid, p.length >= 4 ? p[3].trim() : "");
                    qOpts.putIfAbsent(qid, new ArrayList<>());
                }
            } else if (line.startsWith("OPT§§")) {
                String[] p = line.split("§§", 5);
                if (p.length >= 4) {
                    String qid  = p[1].trim();
                    String val  = p[2].trim();
                    String lbl  = p[3].trim();
                    String frag = p.length >= 5 ? p[4].trim().replace("\\n", "\n") : "";
                    qOpts.computeIfAbsent(qid, k -> new ArrayList<>())
                            .add(new EnhancementOption(val, lbl, frag));
                }
            }
        }

        List<SwaggerInteractiveQuestion> result = new ArrayList<>();
        for (int i = 0; i < issues.size(); i++) {
            CompletenessIssue iss = issues.get(i);
            String qid = "SWG" + (i + 1);
            String text = qTexts.getOrDefault(qid, iss.description);
            String hint = qHints.getOrDefault(qid, "");
            List<EnhancementOption> opts = qOpts.getOrDefault(qid, new ArrayList<>());
            // 確保「跳過」選項存在
            if (opts.stream().noneMatch(o -> "skipThisIssue".equals(o.value))) {
                opts.add(new EnhancementOption("skipThisIssue", "跳過（保持原始 Swagger）", ""));
            }
            result.add(new SwaggerInteractiveQuestion(qid, text, hint,
                    iss.id, iss.location, iss.severity, opts));
        }
        System.out.println("[SwaggerCheck] 解析完成：" + result.size() + " 個互動問題");
        return result;
    }

    private List<SwaggerInteractiveQuestion> buildFallbackInteractiveQuestions(
            List<CompletenessIssue> issues) {
        List<SwaggerInteractiveQuestion> result = new ArrayList<>();
        for (int i = 0; i < issues.size(); i++) {
            CompletenessIssue iss = issues.get(i);
            String qid = "SWG" + (i + 1);
            List<EnhancementOption> opts = List.of(
                    new EnhancementOption("acceptSuggestion", "接受 LLM 建議補充", iss.suggestion != null ? iss.suggestion : ""),
                    new EnhancementOption("skipThisIssue", "跳過（保持原始 Swagger）", "")
            );
            result.add(new SwaggerInteractiveQuestion(qid,
                    "請確認：" + iss.location + " — " + iss.description,
                    iss.severity + " 問題", iss.id, iss.location, iss.severity, opts));
        }
        return result;
    }

    /**
     * 根據使用者在 Stage 1.5 Q&A 中的回答，套用 Swagger 補強。
     * 安全策略：每次 patch 後驗證原始路徑仍存在，若損壞則丟棄該 patch。
     *
     * @param swagger   原始 Swagger 文件
     * @param questions 互動問題列表
     * @param answers   QID → 使用者選擇的 option value（如 "add404only" / "skipThisIssue"）
     * @return 補強後的 Swagger（若全部跳過則回傳原始）
     */
    public String applySwaggerInteractiveAnswers(String swagger,
                                                 List<SwaggerInteractiveQuestion> questions,
                                                 Map<String, String> answers) {
        String current = swagger;
        int patched = 0;

        // 收集原始路徑（用於校驗）
        Set<String> originalPaths = extractAllPaths(swagger);

        for (SwaggerInteractiveQuestion q : questions) {
            String selectedValue = answers.getOrDefault(q.id, "skipThisIssue").trim();
            if ("skipThisIssue".equals(selectedValue) || selectedValue.isEmpty()) continue;

            // 從選項找 yamlFragment
            String fragment = q.options.stream()
                    .filter(o -> o.value.equals(selectedValue))
                    .map(o -> o.yamlFragment)
                    .findFirst().orElse(null);

            if (fragment == null || fragment.isBlank()) {
                // 使用者自由輸入（非選項值）
                if (looksLikeYaml(selectedValue)) {
                    fragment = selectedValue;
                } else {
                    fragment = callLlmForFragment(current, q.location, selectedValue);
                }
            }
            if (fragment == null || fragment.isBlank()) continue;

            String candidate = patchYamlFragment(current, q.location, fragment);

            // 安全驗證：確認所有原始路徑仍然存在
            if (pathsIntact(candidate, originalPaths)) {
                current = candidate;
                patched++;
                System.out.printf("[SwaggerCheck] ✅ 已套用 %s（%s）%n", q.id, q.location);
            } else {
                System.err.printf("[SwaggerCheck] ⚠ %s patch 損壞路徑，已丟棄%n", q.id);
            }
        }

        System.out.printf("[SwaggerCheck] applySwaggerInteractiveAnswers 完成：%d/%d patch 成功%n",
                patched, questions.size());
        return current;
    }

    /** 從 Swagger 中提取所有 API 路徑（/xxx 開頭的 key） */
    private Set<String> extractAllPaths(String swagger) {
        Set<String> paths = new HashSet<>();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"(/[^\"\\s]+)\"\\s*:")
                .matcher(swagger);
        while (m.find()) {
            String p = m.group(1);
            if (p.contains("/") && !p.contains(" ")) paths.add(p);
        }
        // YAML 格式
        java.util.regex.Matcher my = java.util.regex.Pattern
                .compile("^\\s+(/[^\\s:]+)\\s*:", java.util.regex.Pattern.MULTILINE)
                .matcher(swagger);
        while (my.find()) {
            String p = my.group(1);
            if (p.startsWith("/")) paths.add(p);
        }
        return paths;
    }

    /** 驗證所有原始路徑在 candidate 中都仍存在 */
    private boolean pathsIntact(String candidate, Set<String> originalPaths) {
        for (String path : originalPaths) {
            if (!candidate.contains(path)) return false;
        }
        return true;
    }

    private String autoEnhance(String swaggerContent,
                               List<CompletenessIssue> issues) {
        System.out.println("[SwaggerCheck] 自動補強，問題數: " + issues.size());
        String current = swaggerContent;
        int patched = 0;
        Set<String> originalPaths = extractAllPaths(swaggerContent);

        for (CompletenessIssue issue : issues) {
            if (!"HIGH".equals(issue.severity)) continue;
            if (issue.suggestion == null || issue.suggestion.isBlank()) continue;

            String candidate = patchYamlFragment(current, issue.location, issue.suggestion);
            if (!candidate.equals(current)) {
                if (pathsIntact(candidate, originalPaths)) {
                    current = candidate;
                    patched++;
                    System.out.println("[SwaggerCheck] 已 patch: " + issue.id + " @ " + issue.location);
                } else {
                    System.err.println("[SwaggerCheck] ⚠ " + issue.id + " patch 損壞路徑，已丟棄");
                }
            }
        }

        System.out.printf("[SwaggerCheck] 自動補強完成：%d 個 issue patch 成功%n", patched);

        // ── 若補強 patch 數量不足（patch 成功 0 個但仍有 HIGH 問題），
        //    注入 LATGA-HINT 讓後續 LLM 在生成 Karate 腳本時仍以寬鬆假設生成足量 Scenario ──
        long highCount = issues.stream().filter(i -> "HIGH".equals(i.severity)).count();
        if (patched == 0 && highCount > 0) {
            System.out.println("[SwaggerCheck] ⚠ 補強 patch 全數失敗，注入 LATGA-HINT 到 Swagger...");
            current = buildFallbackHint(issues, current);
        }

        return current;
    }

    /**
     * 當 Swagger 補強 patch 全數失敗時，在 Swagger 文件前注入一段 LATGA-HINT 說明。
     *
     * 這段 hint 不修改 Swagger 結構，只是告知後續接收此 Swagger 的 LLM：
     *   1. Swagger 有以下已知缺陷，但不要因此減少 Scenario 或 Examples 數量
     *   2. 請以「最寬鬆假設」推論缺失資訊，繼續生成正向 ≥10 筆、4xx 負向 ≥5 筆
     *
     * 格式：在 Swagger 文字前加上 JSON 區塊注釋（不影響正常 JSON 解析器，
     *        但 LLM 會讀到並遵守）。
     */
    private String buildFallbackHint(List<CompletenessIssue> issues, String swagger) {
        StringBuilder hint = new StringBuilder();
        hint.append("/* ════════════════════════════════════════════════════════════\n");
        hint.append("   LATGA-HINT: Swagger 補強未能自動完成，以下已知缺陷請注意\n");
        hint.append("   ★ 重要：即使 Swagger 有以下缺陷，仍必須生成足量 Scenario：\n");
        hint.append("      正向 Scenario（2xx）: 每個有路徑參數的端點 ≥ 10 筆 Examples\n");
        hint.append("      負向 Scenario（4xx）: 每個有路徑參數的端點 ≥ 5  筆 Examples\n");
        hint.append("   ★ 以下缺陷請用「最寬鬆假設」推論，不得減少 Scenario 數量：\n");

        for (CompletenessIssue issue : issues) {
            if ("HIGH".equals(issue.severity)) {
                hint.append("   [HIGH] ").append(issue.location)
                        .append(" — ").append(issue.description).append("\n");
                hint.append("         → 假設此端點支援標準 4xx 回應（400/404/422），照常生成正向+負向 Scenario\n");
            }
        }

        hint.append("   ════════════════════════════════════════════════════════════ */\n");
        return hint + swagger;
    }


    /**
     * 呼叫 LLM 為每個 issue 生成一道問題 + 2~3 個選項（含對應的 YAML 片段）。
     * 每個選項都帶有 yamlFragment，使用者選擇後直接用 patchYamlFragment() 外科手術式合併，
     * 不讓 LLM 輸出整個 Swagger（避免路徑截斷問題）。
     */
    private List<EnhancementQuestion> generateEnhancementQuestions(
            String swaggerContent, List<CompletenessIssue> issues) {

        List<EnhancementQuestion> questions = new ArrayList<>();
        int qIdx = 0;

        for (CompletenessIssue issue : issues) {
            if ("LOW".equals(issue.severity)) continue;
            qIdx++;
            String qId = "SQ" + qIdx;

            // ── 為每個 issue 呼叫 LLM 生成問題 + 選項 ──────────────────
            EnhancementQuestion q = callLlmForEnhancementQuestion(
                    qId, issue, swaggerContent);
            questions.add(q);
        }
        return questions;
    }

    /**
     * 為單一 issue 呼叫 LLM，生成一道問題和 2~3 個帶 YAML 片段的選項。
     *
     * 輸出格式（每行一個欄位，§§ 分隔）：
     *   QUESTION§§問題文字§§提示
     *   OPT§§value§§label§§yamlFragment
     *   OPT§§value§§label§§yamlFragment
     */
    private EnhancementQuestion callLlmForEnhancementQuestion(
            String qId, CompletenessIssue issue, String swaggerContent) {

        // 從原始 Swagger 取出 issue 所在的 path 區塊（最多 2000 字元上下文）
        String context = extractPathContext(swaggerContent, issue.location, 2000);

        String prompt = """
你是 Swagger/OpenAPI 文件補強助理。
針對以下 Swagger 完整性問題，生成一道問題和 2~3 個供使用者選擇的選項。
每個選項必須包含對應的 YAML 片段（可直接插入 Swagger 的內容）。

【問題資訊】
位置: """ + issue.location + """

說明: """ + issue.description + """

LLM 原始建議:
""" + issue.suggestion + """

【原始 Swagger 片段（此 endpoint 的相關內容）】
""" + context + """

【輸出規則】
1. 第一行：QUESTION§§問題文字（簡短，說清楚要使用者確認什麼）§§提示（可空）
2. 接下來 2~3 行：OPT§§camelCaseValue§§顯示給使用者的說明§§YAML片段
   - yamlFragment 必須是可以直接 patch 進 Swagger 的最小 YAML 內容
   - 例如只補 responses 的 404 定義，不要輸出整個 endpoint
   - yamlFragment 中的換行用 \\n 表示
3. 最後一行選項固定是：OPT§§skipThisIssue§§跳過此問題（維持原始 Swagger）§§

【範例輸出（假設問題是缺少 4xx response）】
QUESTION§§GET /users/{id} 缺少錯誤回應定義，請確認這個 API 會回傳哪些錯誤狀態碼？§§選擇最符合實際 API 行為的選項
OPT§§add404only§§只補 404（資源不存在）§§      '404':\\n        description: Resource not found\\n        content:\\n          application/json:\\n            schema:\\n              type: object
OPT§§add400and404§§補 400 + 404（格式錯誤 + 找不到）§§      '400':\\n        description: Bad request\\n      '404':\\n        description: Resource not found
OPT§§skipThisIssue§§跳過此問題（維持原始 Swagger）§§

【現在請輸出】
""";

        try {
            ChatResponse resp = chatModel.call(new Prompt(prompt));
            String raw = resp.getResult().getOutput().getText().trim();
            return parseEnhancementQuestion(qId, issue, raw);
        } catch (Exception e) {
            System.err.println("[SwaggerCheck] 問題生成失敗 " + qId + ": " + e.getMessage());
            return buildFallbackQuestion(qId, issue);
        }
    }

    /** 解析 LLM 回傳的問題+選項格式 */
    private EnhancementQuestion parseEnhancementQuestion(
            String qId, CompletenessIssue issue, String raw) {

        String questionText = issue.description; // fallback
        String hint = "";
        List<EnhancementOption> opts = new ArrayList<>();

        for (String line : raw.split("\n")) {
            line = line.trim();
            if (line.startsWith("QUESTION§§")) {
                String[] p = line.split("§§", 3);
                if (p.length >= 2) questionText = p[1].trim();
                if (p.length >= 3) hint = p[2].trim();
            } else if (line.startsWith("OPT§§")) {
                String[] p = line.split("§§", 4);
                if (p.length >= 3) {
                    String value       = p[1].trim();
                    String label       = p[2].trim();
                    String yamlFrag    = p.length >= 4 ? p[3].trim() : "";
                    // 把 \n 還原成真正的換行
                    yamlFrag = yamlFrag.replace("\\n", "\n");
                    opts.add(new EnhancementOption(value, label, yamlFrag));
                }
            }
        }

        // 確保「跳過」選項永遠存在
        boolean hasSkip = opts.stream().anyMatch(o -> "skipThisIssue".equals(o.value));
        if (!hasSkip) {
            opts.add(new EnhancementOption("skipThisIssue", "跳過此問題（維持原始 Swagger）", ""));
        }

        System.out.printf("[SwaggerCheck] %s 問題已生成（%d 個選項）: %s%n",
                qId, opts.size(), questionText.substring(0, Math.min(50, questionText.length())));

        return new EnhancementQuestion(qId, questionText, hint,
                issue.id, issue.category, issue.location, issue.suggestion, opts);
    }

    /** LLM 失敗時的備援問題（純文字輸入，無選項） */
    private EnhancementQuestion buildFallbackQuestion(String qId, CompletenessIssue issue) {
        String questionText;
        String hint;
        switch (issue.category) {
            case "RESPONSE_CODES" -> {
                questionText = "在 " + issue.location + " 中，API 實際上會回傳哪些 HTTP 狀態碼？";
                hint = "例如：200 成功, 404 找不到, 400 格式錯誤";
            }
            case "PARAMETERS" -> {
                questionText = issue.location + " 的參數格式或範圍限制為何？";
                hint = "例如：age 最小 0 最大 120；status 只允許 active/inactive";
            }
            case "SCHEMA" -> {
                questionText = issue.location + " 的 request/response 主要欄位有哪些？";
                hint = "可提供 JSON 範例，例如：{\"id\": \"123\", \"name\": \"John\"}";
            }
            default -> {
                questionText = "請補充 " + issue.location + " 的資訊：" + issue.description;
                hint = "";
            }
        }
        List<EnhancementOption> fallbackOpts = List.of(
                new EnhancementOption("skipThisIssue", "跳過此問題（維持原始 Swagger）", "")
        );
        return new EnhancementQuestion(qId, questionText, hint,
                issue.id, issue.category, issue.location, issue.suggestion, fallbackOpts);
    }

    /**
     * 從 Swagger 中提取與 issue.location 相關的路徑區塊（上下文）。
     * issue.location 格式如："GET /users/{id}" 或 "GET /users/{id} > parameters > userId"
     * 只取 path 部分去 Swagger 裡找對應區塊，最多回傳 maxChars 字元。
     */
    private String extractPathContext(String swaggerContent, String location, int maxChars) {
        // 取出 location 裡的路徑部分（去掉 > 後的子位置）
        String pathPart = location.replaceAll("(?i)^(get|post|put|delete|patch)\\s+", "")
                .replaceAll("\\s*>.*", "").trim();
        if (pathPart.isEmpty() || swaggerContent.isBlank()) return "";

        int idx = swaggerContent.indexOf("\"" + pathPart + "\"");
        if (idx < 0) idx = swaggerContent.indexOf(pathPart + ":");
        if (idx < 0) return swaggerContent.substring(0, Math.min(1000, swaggerContent.length()));

        int start = Math.max(0, idx - 50);
        int end   = Math.min(swaggerContent.length(), idx + maxChars);
        return swaggerContent.substring(start, end);
    }

    /**
     * 合併使用者回答 + 選項 yamlFragment 補強 Swagger。
     * 外科手術式：逐 issue/question 把 YAML 片段 patch 進原始 Swagger，
     * 完全不讓 LLM 輸出整個檔案，避免截斷造成路徑消失。
     */
    private String mergeEnhancement(String swaggerContent,
                                    List<CompletenessIssue> issues,
                                    List<EnhancementQuestion> questions) {
        String current = swaggerContent;
        int patched = 0;

        // ── Method A / auto-accept：使用者選了 ACCEPT_LLM → 用 issue.suggestion ──
        for (CompletenessIssue issue : issues) {
            String fragment = null;
            if (issue.resolution == IssueResolution.ACCEPT_LLM) {
                fragment = issue.suggestion;
            } else if (issue.resolution == IssueResolution.MANUAL_INPUT
                    && issue.userInput != null && !issue.userInput.isBlank()) {
                // MANUAL_INPUT：使用者直接貼的 YAML 片段或文字說明
                // 若像 YAML 片段就直接 patch；否則呼叫 LLM 生成對應片段
                if (looksLikeYaml(issue.userInput)) {
                    fragment = issue.userInput;
                } else {
                    fragment = callLlmForFragment(current, issue.location, issue.userInput);
                }
            }
            if (fragment != null && !fragment.isBlank()) {
                String result = patchYamlFragment(current, issue.location, fragment);
                if (!result.equals(current)) { current = result; patched++; }
            }
        }

        // ── Method B（互動問答）：使用者從選項卡選擇 ──────────────────────────────
        for (EnhancementQuestion q : questions) {
            if (q.answer == null || q.answer.isBlank()) continue;
            String selectedValue = q.answer.trim();

            // 找選項對應的 yamlFragment
            String fragment = q.options.stream()
                    .filter(o -> o.value.equals(selectedValue))
                    .map(o -> o.yamlFragment)
                    .findFirst()
                    .orElse(null);

            if (fragment != null && q.freeText != null && !q.freeText.isBlank()) {
                // ✅ 同時有選項 yamlFragment 和補充文字 → 合併成 prompt 讓 LLM 生成新的 patch
                String combinedPrompt = "以下是系統建議的 YAML 片段（根據使用者選擇的選項）：\n"
                        + fragment
                        + "\n\n使用者補充說明：" + q.freeText
                        + "\n\n請根據使用者的補充說明調整上方 YAML 片段，生成最終版本。";
                System.out.printf("[SwaggerCheck] %s 選項+補充文字合併 → 呼叫 LLM 生成 patch%n", q.id);
                fragment = callLlmForFragment(current, q.targetLocation, combinedPrompt);
            } else if (fragment == null) {
                // 純自由輸入（沒有選項）
                if (looksLikeYaml(q.answer)) {
                    fragment = q.answer;
                } else {
                    fragment = callLlmForFragment(current, q.targetLocation, q.answer);
                }
            }
            // fragment != null && freeText 為空 → 直接用選項的 yamlFragment，不呼叫 LLM

            if ("skipThisIssue".equals(selectedValue)
                    || fragment == null || fragment.isBlank()) continue;

            String result = patchYamlFragment(current, q.targetLocation, fragment);
            if (!result.equals(current)) { current = result; patched++; }
        }

        System.out.printf("[SwaggerCheck] mergeEnhancement 完成：%d 個 patch%n", patched);
        return current;
    }

    /**
     * 外科手術式 YAML patch。
     * 策略：在 Swagger 中找 location 對應的 endpoint 區塊，把 fragment 插入或附加到
     * 正確位置。支援 JSON 和 YAML 格式。
     *
     * 若定位失敗或 fragment 為空，回傳原始 swaggerContent。
     */
    private String patchYamlFragment(String swaggerContent,
                                     String location, String fragment) {
        if (fragment == null || fragment.isBlank()) return swaggerContent;
        if (swaggerContent == null || swaggerContent.isBlank()) return swaggerContent;

        // 從 location 解析出 HTTP method 和 path
        // 格式：「GET /users/{id}」或「GET /users/{id} > responses > 200」
        java.util.regex.Matcher locM = java.util.regex.Pattern
                .compile("(?i)(get|post|put|delete|patch)\\s+(/\\S+)")
                .matcher(location);
        if (!locM.find()) {
            // 找不到 method/path，直接 appendix（附加到檔案尾部）
            System.out.println("[SwaggerCheck] patchYamlFragment: 無法解析 location，附加到尾部: " + location);
            return swaggerContent + "\n" + fragment;
        }

        String method   = locM.group(1).toLowerCase();
        String apiPath  = locM.group(2);

        boolean isJson = swaggerContent.trim().startsWith("{");
        if (isJson) {
            return patchJson(swaggerContent, method, apiPath, location, fragment);
        } else {
            return patchYaml(swaggerContent, method, apiPath, location, fragment);
        }
    }

    /**
     * YAML 格式 patch：找到 path 下的 method 區塊，把 fragment 插入 responses/parameters 等。
     */
    private String patchYaml(String yaml, String method, String apiPath,
                             String location, String fragment) {
        String[] lines = yaml.split("\n", -1);
        StringBuilder sb = new StringBuilder();

        // 決定插入目標（responses / parameters / 等）
        String subTarget = extractSubTarget(location); // "responses" / "parameters" / ""

        boolean inPath   = false;
        boolean inMethod = false;
        boolean inserted = false;
        int     methodIndent = -1;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String stripped = line.stripLeading();
            int indent = line.length() - stripped.length();

            // 找到 path 行
            if (!inPath && (stripped.startsWith("\"" + apiPath + "\"")
                    || stripped.startsWith(apiPath + ":"))) {
                inPath = true;
            }

            if (inPath && !inMethod) {
                // 找到 method 行（如 "get:", "post:"）
                if (stripped.startsWith(method + ":")) {
                    inMethod = true;
                    methodIndent = indent;
                    sb.append(line).append("\n");
                    continue;
                }
            }

            if (inMethod && !inserted) {
                // 偵測離開 method 區塊（縮排 ≤ methodIndent 的非空行）
                if (!stripped.isEmpty() && indent <= methodIndent) {
                    // 在離開之前插入 fragment
                    appendFragmentLines(sb, fragment, methodIndent + 2);
                    inserted = true;
                    inMethod = false;
                    inPath   = false;
                }
                // 若找到 subTarget（responses/parameters），插入其內部
                if (!inserted && !subTarget.isEmpty()
                        && stripped.startsWith(subTarget + ":")) {
                    sb.append(line).append("\n");
                    appendFragmentLines(sb, fragment, indent + 2);
                    inserted = true;
                    continue;
                }
            }

            sb.append(line).append("\n");
        }

        // 若迴圈結束都沒插入（method 在最後面），補在尾部
        if (!inserted) {
            appendFragmentLines(sb, fragment, (methodIndent >= 0 ? methodIndent + 2 : 4));
        }

        return sb.toString();
    }

    /** 把 fragment 的各行以指定縮排插入 sb，保留 fragment 內部的相對縮排層次 */
    private void appendFragmentLines(StringBuilder sb, String fragment, int baseIndent) {
        String[] fragmentLines = fragment.split("\n", -1);

        // 計算 fragment 本身的最小縮排（作為基準）
        int minIndent = Integer.MAX_VALUE;
        for (String fl : fragmentLines) {
            if (!fl.isBlank()) {
                int ind = fl.length() - fl.stripLeading().length();
                if (ind < minIndent) minIndent = ind;
            }
        }
        if (minIndent == Integer.MAX_VALUE) minIndent = 0;

        // 插入時：baseIndent + (原始縮排 - 最小縮排) = 保留相對層次
        for (String fl : fragmentLines) {
            if (!fl.isBlank()) {
                int originalIndent = fl.length() - fl.stripLeading().length();
                int newIndent = baseIndent + (originalIndent - minIndent);
                sb.append(" ".repeat(Math.max(0, newIndent)))
                        .append(fl.stripLeading())
                        .append("\n");
            }
        }
    }

    /**
     * JSON 格式 patch（簡化版）：找到對應 path+method 的 JSON 物件，
     * 把 fragment（YAML 或 JSON 片段）轉成 JSON 鍵值後合併。
     * fragment 若是 YAML responses 片段，轉成 JSON 插入 responses 節點。
     */
    private String patchJson(String json, String method, String apiPath,
                             String location, String fragment) {
        String target = "\"" + method + "\"";

        // 找到 path 的出現位置
        int pathIdx = json.indexOf("\"" + apiPath + "\"");
        if (pathIdx < 0) {
            System.out.println("[SwaggerCheck] patchJson: 找不到 path " + apiPath);
            return json;
        }

        int methodIdx = json.indexOf(target, pathIdx);
        if (methodIdx < 0) {
            System.out.println("[SwaggerCheck] patchJson: 找不到 " + method + " @ " + apiPath);
            return json;
        }

        // ── 關鍵修正：從 methodIdx 往後找方法物件的開頭 { ──────────────
        // 舊版直接把 methodIdx 傳給 findMatchingBrace，但那是 "get" 字串的位置，
        // 會從錯誤起點數括號，導致找到錯誤的 } 而破壞整個 JSON。
        int methodObjOpen = json.indexOf('{', methodIdx);
        if (methodObjOpen < 0) return json;

        // 找 method 下的 responses 或 parameters key（限制搜尋範圍到下一個同級 key 之前）
        String subTarget = extractSubTarget(location);
        if (subTarget.isEmpty()) subTarget = "responses";
        String subKey = "\"" + subTarget + "\"";

        // 先找 method 物件的結束位置（從正確的 { 開始計算）
        int methodObjEnd = findMatchingBrace(json, methodObjOpen);
        if (methodObjEnd < 0) return json;

        // 只在 method 物件範圍內搜尋 subKey
        String methodScope = json.substring(methodObjOpen, methodObjEnd + 1);
        int subLocalIdx = methodScope.indexOf(subKey);

        String jsonFragment = yamlFragmentToJsonFields(fragment);
        if (jsonFragment.isBlank()) return json;

        if (subLocalIdx < 0) {
            // subTarget 不存在，在 method 物件關閉前插入
            String insert = ",\"" + subTarget + "\":{" + jsonFragment + "}";
            return json.substring(0, methodObjEnd) + insert + json.substring(methodObjEnd);
        } else {
            // subTarget 已存在，在 { 後面插入（在 methodScope 中操作後拼回）
            int subAbsIdx = methodObjOpen + subLocalIdx;
            int openBrace = json.indexOf('{', subAbsIdx);
            if (openBrace < 0 || openBrace > methodObjEnd) return json;
            return json.substring(0, openBrace + 1)
                    + jsonFragment + ","
                    + json.substring(openBrace + 1);
        }
    }

    /** 簡易 YAML → JSON responses 欄位轉換（用於 JSON 格式 Swagger 的 patch） */
    private String yamlFragmentToJsonFields(String yaml) {
        StringBuilder sb = new StringBuilder();
        for (String line : yaml.split("\n")) {
            line = line.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            // 形如 '404': 或 404: 轉成 "404":{}
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("^'?(\\d+)'?\\s*:")
                    .matcher(line);
            if (m.find()) {
                if (sb.length() > 0) sb.append(",");
                String code = m.group(1);
                // 嘗試取 description
                int nextColon = line.indexOf(":", line.indexOf(":") + 1);
                String desc = nextColon >= 0
                        ? line.substring(nextColon + 1).trim().replace("\"", "\\\"")
                        : "Error " + code;
                sb.append("\"").append(code).append("\":{\"description\":\"").append(desc).append("\"}");
            }
        }
        return sb.toString();
    }

    /** 從 location 字串中提取子目標（responses / parameters 等） */
    private String extractSubTarget(String location) {
        if (location.contains("response")) return "responses";
        if (location.contains("parameter")) return "parameters";
        if (location.contains("requestBody") || location.contains("request")) return "requestBody";
        return "";
    }

    /** 找 JSON 字串中 startIdx 之後的第一個 { 的配對 } 的位置 */
    private int findMatchingBrace(String json, int startIdx) {
        int depth = 0;
        for (int i = startIdx; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    /** 判斷字串是否「像 YAML」（含冒號且不是純句子） */
    private boolean looksLikeYaml(String s) {
        if (s == null || s.isBlank()) return false;
        return s.contains(":") && (s.contains("\n") || s.trim().matches("'?\\d+'?\\s*:.*"));
    }

    /**
     * 使用者輸入的是自然語言描述（不是 YAML），呼叫 LLM 生成對應 YAML 片段。
     * 只請 LLM 生成最小片段，不輸出整個 Swagger。
     */
    private String callLlmForFragment(String swaggerContent,
                                      String location, String userInput) {
        String context = extractPathContext(swaggerContent, location, 1500);
        // 先提取所有原始路徑，注入到 prompt 讓 LLM 知道不能修改
        Set<String> origPaths = extractAllPaths(swaggerContent);
        String pathsHint = origPaths.isEmpty() ? ""
                : "\n【重要】以下是原始 Swagger 中所有 API 路徑，輸出的 YAML 片段絕對不可修改、刪除或重新命名這些路徑：\n"
                + String.join("\n", origPaths.stream().sorted().toList()) + "\n";

        String prompt = """
你是 Swagger 補強助理。根據使用者的說明，生成最小的 YAML 片段來修正指定位置的問題。
只輸出 YAML 片段本身，不要輸出整個 Swagger 文件，不要包 markdown code fence。

【嚴格限制】
❌ 絕對禁止修改任何 API 路徑（paths 下的 key）
❌ 絕對禁止刪除任何 endpoint（路徑 key）
❌ 絕對禁止修改 HTTP method（get/post/put/delete）
✅ 只允許補充或修改：responses、parameters、description、example、summary 等欄位內容
""" + pathsHint + """

位置: """ + location + """

使用者說明: """ + userInput + """

相關 Swagger 片段（上下文）:
""" + context + """

請輸出可直接插入 Swagger 的最小 YAML 片段（只輸出要插入的欄位內容，不要包含路徑 key）：
""";
        try {
            ChatResponse resp = chatModel.call(new Prompt(prompt));
            String raw = resp.getResult().getOutput().getText().trim();
            if (raw.startsWith("```")) {
                raw = raw.replaceAll("^```[a-z]*\\n?", "").replaceAll("```$", "").trim();
            }
            return raw;
        } catch (Exception e) {
            System.err.println("[SwaggerCheck] callLlmForFragment 失敗: " + e.getMessage());
            return "";
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 等待工具方法
    // ════════════════════════════════════════════════════════════════════════

    private boolean waitForState(CompletenessSession session, int timeoutSec,
                                 SessionState... targetStates) {
        long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
        Set<SessionState> targets = new HashSet<>(Arrays.asList(targetStates));

        synchronized (session) {
            while (!targets.contains(session.state)) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) return false;
                try {
                    session.wait(Math.min(remaining, 2000));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }

    private boolean waitForEnhancing(CompletenessSession session, int timeoutSec) {
        long deadline = System.currentTimeMillis() + timeoutSec * 1000L;

        // ✅ Fix Bug 13: use Object.wait() instead of Thread.sleep() so that
        // submitAllAnswers()'s notifyAll() actually wakes this thread immediately,
        // rather than forcing up to 1 s of unnecessary wait per answer.
        synchronized (session) {
            while (true) {
                // Termination conditions
                boolean allAnswered = session.questions.stream()
                        .allMatch(q -> q.answer != null && !q.answer.isBlank());
                if (allAnswered
                        || session.state == SessionState.ENHANCING
                        || session.state == SessionState.SKIPPED) {
                    return true;
                }

                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) return false;

                try {
                    session.wait(Math.min(remaining, 2000));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 靜態工具：取得補強後 Swagger（供 KarateGeneratorGPT 呼叫）
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 取得 Session 中補強後的 Swagger 文件。
     * 若 Session 不存在或已跳過，回傳 null（呼叫方使用原始 Swagger）。
     */
    public static String getEnhancedSwagger(String sessionId) {
        CompletenessSession session = SESSION_STORE.get(sessionId);
        if (session == null) return null;
        if (session.state == SessionState.COMPLETED && session.enhancedSwagger != null) {
            return session.enhancedSwagger;
        }
        return null;
    }

    /**
     * 取得 HIGH 嚴重度問題數量（純分析結果，不需要 Session）。
     */
    public static long countHighIssues(List<CompletenessIssue> issues) {
        return issues.stream().filter(i -> "HIGH".equals(i.severity)).count();
    }
}