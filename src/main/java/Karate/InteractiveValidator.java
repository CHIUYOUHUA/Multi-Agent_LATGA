package Karate;

import FileChooser.MultiFileChooser.FileData;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * InteractiveValidator v3.1
 *
 * ✅ v3.1 新增：
 *   1. 4xx 全集補充 409 Conflict：STATUS_NEG_4XX 與 STATUS_NEG_MIXED_FORBIDDEN 均已更新
 *
 * ✅ v2.0 新增（保留）：
 *   1. 等價劃分類別 (EquivalenceClass) — 4xx 和 5xx 強制分離，不可混合
 *   2. 每個問題回答後，系統自動產出對應的 EP 規則（正向 / 4xx 負向 / 5xx 負向）
 *   3. buildEnrichedPrompt() 輸出明確分組的斷言規則
 *   4. QuestionOption — 每個問題可附帶預設選項（讓前端渲染 checkbox 選項）
 *   5. EpRule — 結構化等價劃分規則，含 endpoint / epType / statusGroup
 *
 * ════════════════════════════════════════════════════════════════════════════
 * 斷言分組規則（核心設計）
 * ════════════════════════════════════════════════════════════════════════════
 *   POSITIVE     → match [200, 201, 202, 204] contains responseStatus
 *   NEGATIVE_4XX → match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus
 *   NEGATIVE_5XX → match [500, 502, 503] contains responseStatus
 *   ❌ 禁止混合：match [400, 500] — 4xx 和 5xx 是不同等價類別
 * ════════════════════════════════════════════════════════════════════════════
 */
public class InteractiveValidator {

    private final ChatModel chatModel;

    // ────────────────────────────────────────────────────────────────────────
    // 等價劃分狀態碼群組常數
    // ────────────────────────────────────────────────────────────────────────

    /** 正向測試的合法狀態碼集合 */
    public static final String STATUS_POSITIVE  = "match [200, 201, 202, 204] contains responseStatus";
    /** 4xx 負向測試（用戶端錯誤） */
    public static final String STATUS_NEG_4XX   = "match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus";
    /** 5xx 負向測試（伺服器錯誤） */
    public static final String STATUS_NEG_5XX   = "match [500, 502, 503] contains responseStatus";
    /** 4xx + 5xx 混合（禁用！僅用於訊息提示） */
    public static final String STATUS_NEG_MIXED_FORBIDDEN =
            "match [400, 401, 403, 404, 405, 409, 422, 429, 500, 502, 503] contains responseStatus";

    // ────────────────────────────────────────────────────────────────────────
    // 等價劃分類型列舉
    // ────────────────────────────────────────────────────────────────────────

    public enum EpType {
        /** 正向等價類：合法輸入，預期 2xx */
        POSITIVE,
        /** 負向等價類 — 用戶端錯誤（無效輸入、不存在資源、權限等），預期 4xx */
        NEGATIVE_4XX,
        /** 負向等價類 — 伺服器錯誤（服務異常、第三方依賴等），預期 5xx */
        NEGATIVE_5XX
    }

    // ────────────────────────────────────────────────────────────────────────
    // 資料結構
    // ────────────────────────────────────────────────────────────────────────

    /** 問題的預設選項（供前端渲染 checkbox） */
    public static class QuestionOption {
        public final String value;
        public final String label;
        public final EpType epType;          // 選此選項代表哪種 EP 類型

        public QuestionOption(String value, String label, EpType epType) {
            this.value  = value;
            this.label  = label;
            this.epType = epType;
        }
    }

    /** 一個問題（含 LLM 生成的預設選項） */
    public static class Question {
        public final String id;
        public final String topic;
        public final String text;
        public final String hint;
        public final boolean required;
        /** 前端 checkbox 選項（由 LLM 生成，可為空） */
        public final List<QuestionOption> options;

        public Question(String id, String topic, String text, String hint, boolean required) {
            this.id       = id;
            this.topic    = topic;
            this.text     = text;
            this.hint     = hint;
            this.required = required;
            this.options  = new ArrayList<>();
        }

        public Question(String id, String topic, String text, String hint,
                        boolean required, List<QuestionOption> options) {
            this.id       = id;
            this.topic    = topic;
            this.text     = text;
            this.hint     = hint;
            this.required = required;
            this.options  = options != null ? options : new ArrayList<>();
        }

        @Override
        public String toString() {
            return String.format("[%s] (%s) %s", id, topic, text);
        }
    }

    public static class Answer {
        public final String questionId;
        public final String questionText;
        public final String answerText;

        public Answer(String questionId, String questionText, String answerText) {
            this.questionId   = questionId;
            this.questionText = questionText;
            this.answerText   = answerText;
        }
    }

    /**
     * 結構化等價劃分規則（由使用者回答提煉而來）。
     * 每條規則對應一個 Scenario 的斷言策略。
     */
    public static class EpRule {
        /** API endpoint（如 /breed/{breed}/images） */
        public final String endpoint;
        /** 等價類型 */
        public final EpType epType;
        /** 對應的 Karate 斷言字串 */
        public final String karateAssertion;
        /** 使用者說明（從問答中提煉） */
        public final String description;
        /** 觸發此 EP 的輸入例子 */
        public final List<String> exampleInputs;

        public EpRule(String endpoint, EpType epType, String karateAssertion,
                      String description, List<String> exampleInputs) {
            this.endpoint        = endpoint;
            this.epType          = epType;
            this.karateAssertion = karateAssertion;
            this.description     = description;
            this.exampleInputs   = exampleInputs != null ? exampleInputs : new ArrayList<>();
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    // v3.0 新增資料結構：Endpoint 層級問答與 Scenario 生成計畫
    // ────────────────────────────────────────────────────────────────────────

    /**
     * 單一 Endpoint 的問題群組。
     * LLM 按 Endpoint 分組生成問題，前端逐組顯示。
     */
    public static class EndpointQuestionGroup {
        /** 顯示用 key，例如 "GET /breed/{breed}/images" */
        public final String endpointKey;
        public final String method;
        public final String path;
        /** 此 Endpoint 的問題列表（通常 2~3 個） */
        public final List<Question> questions;
        /** 使用者回答完後由 LLM 填入的 Scenario 計畫 */
        public ScenarioPlanForEndpoint plan;

        public EndpointQuestionGroup(String method, String path, List<Question> questions) {
            this.method      = method.toUpperCase();
            this.path        = path;
            this.endpointKey = this.method + " " + path;
            this.questions   = new ArrayList<>(questions);
            this.plan        = null;
        }
    }

    /**
     * LLM 根據使用者回答判斷後，為單一 Endpoint 產生的 Scenario 生成計畫。
     *
     * 每個 assertionGroup（POSITIVE / NEGATIVE_4XX / NEGATIVE_5XX）
     * 都會生成一個獨立的 Scenario Outline——三者絕對不能混用。
     */
    public static class ScenarioPlanForEndpoint {
        public final String endpointKey;
        /** 要生成哪幾個等價類別的 Scenario（可以是 1~3 個，每個各自獨立） */
        public final List<ScenarioGroup> groups;
        /** LLM 的判斷理由 */
        public final String reasoning;

        public ScenarioPlanForEndpoint(String endpointKey,
                                       List<ScenarioGroup> groups,
                                       String reasoning) {
            this.endpointKey = endpointKey;
            this.groups      = new ArrayList<>(groups);
            this.reasoning   = reasoning;
        }
    }

    /**
     * 一個等價類別對應的 Scenario 生成指令。
     */
    public static class ScenarioGroup {
        /** 等價類型：POSITIVE / NEGATIVE_4XX / NEGATIVE_5XX */
        public final EpType epType;
        /** 對應的 Karate 斷言（完整字串） */
        public final String karateAssertion;
        /** 要放進 Examples 的具體測試值（LLM 根據回答給出） */
        public final List<String> exampleValues;
        /** Scenario 名稱後綴建議（LLM 給出，如 "valid breed names"） */
        public final String scenarioNameHint;

        public ScenarioGroup(EpType epType, String karateAssertion,
                             List<String> exampleValues, String scenarioNameHint) {
            this.epType          = epType;
            this.karateAssertion = karateAssertion;
            this.exampleValues   = exampleValues != null ? new ArrayList<>(exampleValues)
                    : new ArrayList<>();
            this.scenarioNameHint = scenarioNameHint;
        }
    }

    /**
     * v3.0 Session：在原有 Q&A session 基礎上，額外儲存
     * 按 Endpoint 分組的問答進度與 Scenario 計畫。
     */
    public static class EndpointQaSession {
        public final String sessionId;
        public final List<EndpointQuestionGroup> groups;
        /** 目前正在回答第幾個 Endpoint（前端用） */
        public volatile int currentGroupIndex;
        /** 所有 Endpoint 都問完且計畫生成完畢 */
        public volatile boolean allPlansReady;
        /** 每個 Endpoint 的回答：groupIndex → Map<questionId, answerText> */
        public final List<Map<String, String>> groupAnswers;

        public EndpointQaSession(String sessionId,
                                 List<EndpointQuestionGroup> groups) {
            this.sessionId         = sessionId;
            this.groups            = new ArrayList<>(groups);
            this.currentGroupIndex = 0;
            this.allPlansReady     = false;
            this.groupAnswers      = new ArrayList<>();
            for (int i = 0; i < groups.size(); i++)
                this.groupAnswers.add(Collections.synchronizedMap(new LinkedHashMap<>()));
        }

        public synchronized boolean isCurrentGroupAnswered() {
            if (currentGroupIndex >= groups.size()) return true;
            EndpointQuestionGroup g = groups.get(currentGroupIndex);
            Map<String, String> ans = groupAnswers.get(currentGroupIndex);
            return g.questions.stream()
                    .filter(q -> q.required)
                    .allMatch(q -> ans.containsKey(q.id));
        }

        public synchronized boolean isAllGroupsDone() {
            return currentGroupIndex >= groups.size();
        }
    }

    /** v3.0：Endpoint Q&A Session 存儲 */
    private static final Map<String, EndpointQaSession> EP_QA_SESSION_STORE =
            new ConcurrentHashMap<>();

    public static class InteractiveSession {
        public final String sessionId;
        public final List<Question> questions;
        public final Map<String, String> answers;
        /** v2.0：使用者回答後解析出的 EP 規則 */
        public final List<EpRule> epRules;
        /**
         * v3.2 新增：使用者每個問題點選的選項物件。
         * key = questionId，value = 對應的 QuestionOption（自由輸入則無此 key）。
         * 用途：
         *   1. Log 中顯示選項 label 和 epType
         *   2. buildEnrichedPromptWithOptions() 直接把 epType 和具體指令送給 LLM
         */
        public final Map<String, QuestionOption> selectedOptions;
        public volatile boolean completed;

        public InteractiveSession(String sessionId, List<Question> questions) {
            this.sessionId       = sessionId;
            this.questions       = Collections.unmodifiableList(new ArrayList<>(questions));
            this.answers         = Collections.synchronizedMap(new LinkedHashMap<>());
            this.epRules         = Collections.synchronizedList(new ArrayList<>());
            this.selectedOptions = Collections.synchronizedMap(new LinkedHashMap<>());
            this.completed       = false;
        }

        public synchronized void addAnswer(String questionId, String answerText) {
            answers.put(questionId, answerText);
            boolean allRequired = questions.stream()
                    .filter(q -> q.required)
                    .allMatch(q -> answers.containsKey(q.id));
            if (allRequired) completed = true;
        }

        /**
         * 記錄使用者點選的選項（由 submitAnswer 呼叫）。
         *
         * 前端送來的 answerText 有兩種格式：
         *   A. 括號格式（前端選項模式）: "[EP類別:NEGATIVE_4XX] [選項:notFound404,badFormat400]"
         *   B. 純值格式（舊版相容）   : "notFound404,badFormat400"
         *
         * 兩種格式都需要從中提取 option value，比對 question.options 找到匹配的 QuestionOption。
         */
        public synchronized void addAnswerWithOption(String questionId, String answerText) {
            addAnswer(questionId, answerText);

            questions.stream()
                    .filter(q -> q.id.equals(questionId))
                    .findFirst()
                    .ifPresent(q -> {
                        if (q.options.isEmpty()) return;

                        // ── 提取 option value 集合 ─────────────────────────────────
                        Set<String> submitted;
                        // 嘗試從 [選項:val1,val2] 括號格式提取
                        java.util.regex.Matcher bracketM = java.util.regex.Pattern
                                .compile("\\[選項:([^\\]]+)\\]")
                                .matcher(answerText);
                        if (bracketM.find()) {
                            // 格式 A：從括號內取出逗號分隔的 value 清單
                            submitted = new HashSet<>(
                                    Arrays.asList(bracketM.group(1).trim().split(",\\s*")));
                        } else {
                            // 格式 B：整個 answerText 就是逗號分隔的 value 清單
                            submitted = new HashSet<>(
                                    Arrays.asList(answerText.trim().split(",\\s*")));
                        }

                        // ── 比對 QuestionOption，找到第一個符合的 ─────────────────
                        q.options.stream()
                                .filter(opt -> submitted.stream()
                                        .anyMatch(v -> v.trim().equalsIgnoreCase(opt.value)))
                                .findFirst()
                                .ifPresent(opt -> selectedOptions.put(questionId, opt));
                    });
        }

        public synchronized boolean isCompleted() {
            return completed;
        }
    }

    private static final Map<String, InteractiveSession> SESSION_STORE  = new ConcurrentHashMap<>();
    private static final Map<String, Queue<String>> CHECKLIST_MESSAGE_STORE = new ConcurrentHashMap<>();

    // ────────────────────────────────────────────────────────────────────────
    // 建構子
    // ────────────────────────────────────────────────────────────────────────

    public InteractiveValidator(ChatModel chatModel) {
        this.chatModel = chatModel;
    }

    // ────────────────────────────────────────────────────────────────────────
    // 主要公開方法
    // ────────────────────────────────────────────────────────────────────────

    /**
     * 執行對話式驗證的完整流程（Web 模式）。
     *
     * @param karateContent  Stage 1 修正後的 Karate 腳本
     * @param fileDataList   包含 Swagger + odg 的檔案列表
     * @param sessionId      由外部傳入的唯一 ID（通常是 execId）
     * @return enrichedPrompt，包含使用者定義的等價劃分規則（4xx/5xx 分離）
     */
    public String run(String karateContent, List<FileData> fileDataList, String sessionId) {
        System.out.println("\n" + "═".repeat(80));
        System.out.println("【對話式驗證】分析 API 並向使用者提問");
        System.out.println("═".repeat(80));

        String swaggerContent = extractSwaggerContent(fileDataList);
        String odgContent     = extractOdgContent(fileDataList);

        System.out.println("  [Step A] 呼叫 GPT 生成問題...");
        List<Question> questions = generateQuestions(karateContent, swaggerContent, odgContent);

        if (questions.isEmpty()) {
            System.out.println("  [!] 無法生成問題，跳過對話式驗證");
            return "";
        }

        InteractiveSession session = new InteractiveSession(sessionId, questions);
        SESSION_STORE.put(sessionId, session);

        System.out.println(String.format(
                "  [Step B] 問題已放入 SESSION_STORE，共 %d 個（Session: %s）",
                questions.size(), sessionId));
        for (Question q : questions) {
            System.out.println(String.format("    %s [%s] %s", q.id, q.topic, q.text));
            if (q.hint != null && !q.hint.isEmpty())
                System.out.println(String.format("        提示：%s", q.hint));
        }

        System.out.println("  [Step D] 等待使用者回答（最多 300 秒）...");
        boolean answered = waitForAnswers(session, 300);

        if (!answered) {
            System.out.println("  [!] 等待逾時，填入預設值繼續");
            fillDefaultAnswers(session);
        } else {
            System.out.println("  [OK] 使用者已完成所有回答");
        }

        String enriched = buildEnrichedPrompt(swaggerContent, odgContent, session.answers);
        System.out.println("  [OK] 對話式驗證完成，已組合使用者定義的等價劃分規則");

        SESSION_STORE.remove(sessionId);
        return enriched;
    }

    /**
     * Console 模式（本地測試用，直接從 stdin 讀取答案）。
     */
    public String runConsole(String karateContent, List<FileData> fileDataList) {
        String swaggerContent = extractSwaggerContent(fileDataList);
        String odgContent     = extractOdgContent(fileDataList);

        List<Question> questions = generateQuestions(karateContent, swaggerContent, odgContent);
        if (questions.isEmpty()) return "";

        System.out.println("\n" + "═".repeat(80));
        System.out.println("【對話式驗證】請回答以下問題（直接按 Enter 跳過）");
        System.out.println("═".repeat(80));

        Map<String, String> answers = new LinkedHashMap<>();
        Scanner scanner = new Scanner(System.in);
        for (Question q : questions) {
            System.out.println(String.format("\n%s [%s] %s", q.id, q.topic, q.text));
            if (q.hint != null && !q.hint.isEmpty())
                System.out.println("   提示：" + q.hint);
            if (!q.options.isEmpty()) {
                System.out.println("   選項：");
                for (QuestionOption opt : q.options)
                    System.out.println("     [" + opt.value + "] " + opt.label);
            }
            System.out.print("   您的回答：");
            String ans = scanner.nextLine().trim();
            if (!ans.isEmpty()) answers.put(q.id, ans);
        }

        return buildEnrichedPrompt(swaggerContent, odgContent, answers);
    }

    // ────────────────────────────────────────────────────────────────────────
    // Session 管理（供 InteractiveController 呼叫）
    // ────────────────────────────────────────────────────────────────────────

    public static InteractiveSession getSession(String sessionId) {
        return SESSION_STORE.get(sessionId);
    }

    public static void submitAnswer(String sessionId, String questionId, String answerText) {
        InteractiveSession session = SESSION_STORE.get(sessionId);
        if (session != null) {
            session.addAnswerWithOption(questionId, answerText);

            Question question = session.questions.stream()
                    .filter(q -> q.id.equals(questionId))
                    .findFirst().orElse(null);
            String questionText = question != null ? question.text : "(unknown question)";
            QuestionOption matchedOption = session.selectedOptions.get(questionId);

            // 嘗試從括號格式提取 EP 類別（用於 log 顯示）
            String epDisplay = null;
            java.util.regex.Matcher epM = java.util.regex.Pattern
                    .compile("\\[EP類別:([^\\]]+)\\]").matcher(answerText);
            if (epM.find()) epDisplay = epM.group(1).trim();

            System.out.println("  ┌─ [ANSWER RECEIVED] ─────────────────────────────────────");
            System.out.printf("  │  QID    : %s%n", questionId);
            System.out.printf("  │  Q      : %s%n", questionText);
            System.out.printf("  │  A      : %s%n", answerText.isEmpty() ? "(skipped)" : answerText);
            if (matchedOption != null) {
                System.out.printf("  │  Option : [%s] %s%n", matchedOption.value, matchedOption.label);
                System.out.printf("  │  EP類型 : %s%n", matchedOption.epType.name());
            } else if (epDisplay != null) {
                System.out.printf("  │  EP類型 : %s (括號格式)%n", epDisplay);
            } else if (!answerText.isEmpty()) {
                System.out.println("  │  Option : (自由輸入)");
            }
            System.out.printf("  │  Session completed: %s%n", session.isCompleted());
            System.out.println("  └────────────────────────────────────────────────────────");
        } else {
            System.out.println("  [InteractiveValidator] 警告：Session 不存在 - " + sessionId);
        }
    }

    public static void skipSession(String sessionId) {
        InteractiveSession session = SESSION_STORE.get(sessionId);
        if (session != null) {
            session.completed = true;
            System.out.println("  [InteractiveValidator] Session 已跳過: " + sessionId);
        }
    }

    public static Set<String> getAllSessionIds() {
        return Collections.unmodifiableSet(SESSION_STORE.keySet());
    }

    // ════════════════════════════════════════════════════════════════════════
    // v3.0：Endpoint 分組問答 + LLM 判斷 Scenario 計畫
    // ════════════════════════════════════════════════════════════════════════

    /**
     * v3.0 主入口：
     *   ① LLM 分析 Swagger，按每個 Endpoint 生成問題
     *   ② 建立 EndpointQaSession，放入 EP_QA_SESSION_STORE（前端開始輪詢）
     *   ③ 等待前端逐 Endpoint 回答完畢
     *   ④ LLM 分析所有回答，為每個 Endpoint 判斷要生成哪些 Scenario
     *   ⑤ 回傳結構化 Scenario 計畫列表（供 regenerate 使用）
     *
     * @return 每個 Endpoint 的 ScenarioPlanForEndpoint 列表
     */
    public List<ScenarioPlanForEndpoint> runEndpointGroupedQa(
            String karateContent, List<FileData> fileDataList,
            String sessionId, int timeoutSec, int maxQuestionsPerEndpoint) {

        System.out.println("\n" + "═".repeat(72));
        System.out.println("【v3.0 Endpoint 分組問答】分析每個 API Endpoint 的測試需求");
        System.out.printf("  每 Endpoint 最多問題數：%s%n",
                maxQuestionsPerEndpoint <= 0 ? "預設(2~3)" : maxQuestionsPerEndpoint);
        System.out.println("═".repeat(72));

        String swaggerContent = extractSwaggerContent(fileDataList);
        String odgContent     = extractOdgContent(fileDataList);

        // ① LLM 按 Endpoint 生成分組問題
        System.out.println("  [Step 1] LLM 分析 Swagger，按 Endpoint 生成問題...");
        List<EndpointQuestionGroup> groups =
                generateEndpointGroupedQuestions(karateContent, swaggerContent, odgContent,
                        maxQuestionsPerEndpoint);

        if (groups.isEmpty()) {
            System.out.println("  ⚠️  無法生成分組問題，fallback 到舊版 run()");
            return Collections.emptyList();
        }
        System.out.printf("  ✅ 生成 %d 個 Endpoint 問題群組%n", groups.size());
        groups.forEach(g -> System.out.printf("    %s → %d 個問題%n",
                g.endpointKey, g.questions.size()));

        // ② 建立 Session 並放入 Store（前端開始輪詢）
        EndpointQaSession epSession = new EndpointQaSession(sessionId, groups);
        EP_QA_SESSION_STORE.put(sessionId, epSession);
        System.out.printf("  [Step 2] EndpointQaSession 已放入 Store (session: %s)%n", sessionId);

        // ③ 等待前端逐 Endpoint 回答完畢
        System.out.printf("  [Step 3] 等待前端回答（最多 %d 秒）...%n", timeoutSec);
        boolean done = waitForEndpointQa(epSession, timeoutSec);
        if (!done) {
            System.out.println("  ⏰ 等待逾時，對未回答的問題填入預設值");
            fillDefaultEndpointAnswers(epSession);
        } else {
            System.out.println("  ✅ 所有 Endpoint 問答完成");
        }

        // ④ LLM 分析回答，為每個 Endpoint 判斷 Scenario 計畫
        System.out.println("  [Step 4] LLM 判斷每個 Endpoint 的 Scenario 生成計畫...");
        List<ScenarioPlanForEndpoint> plans =
                judgeScenarioPlans(groups, epSession.groupAnswers, swaggerContent);
        System.out.printf("  ✅ 生成 %d 個 Endpoint 的 Scenario 計畫%n", plans.size());
        plans.forEach(p -> System.out.printf("    %s → %d 組 Scenario%n",
                p.endpointKey, p.groups.size()));

        // 清理 Session
        EP_QA_SESSION_STORE.remove(sessionId);
        return plans;
    }

    /**
     * v3.1 Global Q&A Session.
     *
     * Replaces the per-endpoint loop (runEndpointGroupedQa) with a single session
     * that covers ALL endpoints in 3-5 questions.
     *
     * Why: per-endpoint loop causes N * wait_time latency. With 10 endpoints and
     * 300s timeout each, worst case is 50 minutes of waiting. A global session
     * collapses this into one wait regardless of endpoint count.
     *
     * Question strategy:
     *   Q1 (boundary)  - do any parameters have known length / value constraints?
     *   Q2 (invalid)   - what inputs will the API reject with 4xx?
     *   Q3 (server)    - is a 5xx response possible? (determines whether to generate 5xx scenarios)
     *   Q4 (list_api)  - is there a list/enum endpoint to fetch valid values from?
     *   Q5 (depth)     - test depth preference: minimal / standard / exhaustive
     *
     * @return enrichedPrompt string for regenerateWithEquivalencePartitioning()
     */

    public String runGlobalQaSession(String karateContent, List<FileData> fileDataList,
                                     String sessionId, int timeoutSec,
                                     int maxQuestionsHint) {

        System.out.println("\n" + "-".repeat(72));
        System.out.println("[STAGE 1.5] Global Q&A - asking once for all endpoints");
        System.out.printf("  Question count hint: %s%n",
                maxQuestionsHint <= 0 ? "default (3-5)" : maxQuestionsHint);
        System.out.println("-".repeat(72));

        System.out.println("\n" + "-".repeat(72));
        System.out.println("[STAGE 1.5] Global Q&A - asking once for all endpoints");
        System.out.printf("  Question count hint: %s%n",
                maxQuestionsHint <= 0 ? "default (3-5)" : maxQuestionsHint);
        System.out.println("-".repeat(72));

        String swaggerContent = extractSwaggerContent(fileDataList);
        String odgContent     = extractOdgContent(fileDataList);

        // Step A: LLM generates global EP questions (not per-endpoint)
        System.out.println("  [Step A] Generating global questions...");
        List<Question> questions = generateGlobalQuestions(
                karateContent, swaggerContent, odgContent, maxQuestionsHint);

        if (questions.isEmpty()) {
            System.out.println("  [Step A] Could not generate questions - skipping interactive Q&A");
            return "";
        }
        System.out.println("  [Step A] Generated " + questions.size() + " question(s)");
        System.out.println("  ┌─ Questions sent to frontend ─────────────────────────────────────────");
        for (Question q : questions) {
            System.out.printf("  │  %s [%s] %s%n", q.id, q.topic, q.text);
            if (q.hint != null && !q.hint.isEmpty())
                System.out.printf("  │       hint: %s%n", q.hint);
            if (!q.options.isEmpty()) {
                System.out.println("  │       options:");
                for (QuestionOption opt : q.options)
                    System.out.printf("  │         • [%s] %s%n", opt.value, opt.label);
            }
        }
        System.out.println("  └──────────────────────────────────────────────────────────────────────");

        // Step B: Put into SESSION_STORE (frontend polls /questions/{sessionId})
        InteractiveSession session = new InteractiveSession(sessionId, questions);
        SESSION_STORE.put(sessionId, session);
        System.out.println("  [Step B] Session stored: " + sessionId);

        // Step C: Wait for answers
        System.out.printf("  [Step C] Waiting for answers (max %d sec)...%n", timeoutSec);
        boolean answered = waitForAnswers(session, timeoutSec);
        if (!answered) {
            System.out.println("  [Step C] Timeout - using defaults");
            fillDefaultAnswers(session);
        } else {
            System.out.println("  [Step C] All questions answered");
        }

        // Step D log: print each Q→A pair with matched option
        System.out.println("  ┌─ User Answers Collected ─────────────────────────────────────────────");
        for (Question q : session.questions) {
            String ans = session.answers.getOrDefault(q.id, "(no answer)");
            QuestionOption opt = session.selectedOptions.get(q.id);

            // 從括號格式提取 EP 類別（log 顯示用）
            java.util.regex.Matcher epM = java.util.regex.Pattern
                    .compile("\\[EP類別:([^\\]]+)\\]").matcher(ans);
            String bracketEp = epM.find() ? epM.group(1).trim() : null;

            java.util.regex.Matcher selM = java.util.regex.Pattern
                    .compile("\\[選項:([^\\]]+)\\]").matcher(ans);
            String bracketSel = selM.find() ? selM.group(1).trim() : null;

            System.out.printf("  │  %s [%s] %s%n", q.id, q.topic, q.text);
            System.out.printf("  │       → Answer : %s%n", ans);
            if (opt != null) {
                System.out.printf("  │       → Option : [%s] %s  (EP=%s)%n",
                        opt.value, opt.label, opt.epType.name());
            } else if (bracketEp != null) {
                System.out.printf("  │       → EP類型 : %s%s%n",
                        bracketEp,
                        bracketSel != null ? "  選項: " + bracketSel : "");
            } else if (!ans.equals("(no answer)") && !ans.contains("[使用者未回答")) {
                System.out.println("  │       → Option : (自由輸入)");
            }
        }
        System.out.println("  └──────────────────────────────────────────────────────────────────────");

        // Step D: Build enriched prompt from answers + selected options + question topics
        Map<String, String> questionTopics = new LinkedHashMap<>();
        for (Question q : session.questions) {
            questionTopics.put(q.id, q.topic);
        }
        String enriched = buildEnrichedPromptWithOptions(swaggerContent, odgContent,
                session.answers, session.selectedOptions, questionTopics);

        System.out.println("  [Step D] Enriched prompt built (" + enriched.length() + " chars)");

        SESSION_STORE.remove(sessionId);
        return enriched;
    }

    /**
     * v3.2：Swagger-Aware Global Question Generation
     *
     * 舊版問題：問題太泛型（"cover boundary values"），LLM 不知道要問什麼，
     *           導致：
     *             ① 不問 query param 的合法範圍 → LLM 自己猜 availableBridgeDays=0 合法
     *             ② 不問「無效輸入回 404 還是 500」→ LLM 猜錯斷言
     *             ③ 不驗證 endpoint 路徑存在 → LLM 捏造 PublicHoliday（單數）
     *
     * 新版邏輯：
     *   Step 1 (Java)  : 從 Swagger 預先提取「問題素材」— endpoint 清單、
     *                    每個參數的 type/required/enum/min/max
     *   Step 2 (Prompt): 把素材注入 LLM，告訴它「針對這些具體情況生成問題」
     *   Step 3 (Format): 選項直接包含 Swagger 裡的實際值，
     *                    以及對應的 EP 類型（POSITIVE/NEGATIVE_4XX/NEGATIVE_5XX）
     *
     * 泛化設計：所有邏輯從 Swagger 提取，不 hardcode 任何 API 特定業務邏輯。
     */
    private List<Question> generateGlobalQuestions(String karateContent, String swaggerContent,
                                                   String odgContent, int maxHint) {
        int targetCount = (maxHint <= 0) ? 5 : Math.max(3, Math.min(maxHint, 8));

        // ── Step 1：Java 預先解析 Swagger，提取問題素材 ────────────────────────
        ApiContextForQuestions ctx = extractApiContextForQuestions(swaggerContent);

        StringBuilder prompt = new StringBuilder();

        // ── 核心角色定義 ────────────────────────────────────────────────────────
        prompt.append("You are an API test design expert helping generate Karate test scripts.\n");
        prompt.append("Generate exactly ").append(targetCount).append(" questions to fill in ");
        prompt.append("knowledge gaps that CANNOT be inferred from Swagger alone.\n\n");

        // ── 斷言規則先告知 LLM（讓選項能直接對應斷言）──────────────────────────
        prompt.append("=== KARATE ASSERTION RULES (used in test script) ===\n");
        prompt.append("POSITIVE     → Then match [200, 201, 202, 204] contains responseStatus\n");
        prompt.append("NEGATIVE_4XX → Then match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus\n");
        prompt.append("NEGATIVE_5XX → Then match [500, 502, 503] contains responseStatus\n");
        prompt.append("RULE: 4xx and 5xx must NEVER appear in the same match list.\n\n");

        // ── Step 2：注入從 Swagger 提取的結構化素材 ────────────────────────────
        prompt.append("=== API CONTEXT (extracted from Swagger) ===\n");
        prompt.append("\n[Confirmed Endpoint Paths - only test these exact paths]\n");
        if (ctx.endpointLines.isEmpty()) {
            prompt.append("(Could not extract paths - ask user to confirm endpoint list)\n");
        } else {
            ctx.endpointLines.forEach(ep -> prompt.append("  ").append(ep).append("\n"));
        }

        if (!ctx.integerParamsWithoutBounds.isEmpty()) {
            prompt.append("\n[Integer parameters WITHOUT explicit min/max in Swagger]\n");
            prompt.append("  These need user confirmation for valid/invalid value ranges:\n");
            ctx.integerParamsWithoutBounds.forEach(p ->
                    prompt.append("  • ").append(p).append("\n"));
        }

        if (!ctx.queryParams.isEmpty()) {
            prompt.append("\n[Query parameters (optional/required)]\n");
            prompt.append("  These often have implicit valid ranges NOT in Swagger:\n");
            ctx.queryParams.forEach(p -> prompt.append("  • ").append(p).append("\n"));
        }

        if (!ctx.enumParams.isEmpty()) {
            prompt.append("\n[Enum parameters with defined values]\n");
            ctx.enumParams.forEach(p -> prompt.append("  • ").append(p).append("\n"));
        }

        if (!ctx.stringPathParams.isEmpty()) {
            prompt.append("\n[String path parameters (no enum, no type constraint)]\n");
            prompt.append("  For these: what status does the API return when the value doesn't exist?\n");
            ctx.stringPathParams.forEach(p -> prompt.append("  • ").append(p).append("\n"));
        }

        // ── Step 3：告訴 LLM 每種情況要問什麼 ─────────────────────────────────
        prompt.append("\n=== QUESTION DESIGN RULES (for each situation above) ===\n\n");

        prompt.append("SITUATION A — Integer/numeric path parameter, no Swagger min/max defined:\n");
        prompt.append("  Ask TWO sub-questions in one:\n");
        prompt.append("    A1. What is the VALID value range for this parameter? (for positive Examples)\n");
        prompt.append("    A2. What values does the API explicitly reject? (for negative Examples)\n");
        prompt.append("  CRITICAL RULE for options:\n");
        prompt.append("    - Extreme or boundary values (e.g. very large numbers, very old dates) must be tagged\n");
        prompt.append("      NEGATIVE_4XX as boundary test values, even if the API might technically accept them.\n");
        prompt.append("    - Values with wrong FORMAT for the parameter type (e.g. letters for a numeric param)\n");
        prompt.append("      MUST be tagged NEGATIVE_4XX — invalid format is never positive.\n");
        prompt.append("    - Do NOT create options that mix boundary-invalid values with valid values.\n");
        if (!ctx.integerParamsWithoutBounds.isEmpty()) {
            // 從 ctx 取第一個實際參數名稱當範例，不寫死 "year"
            String exampleParam = ctx.integerParamsWithoutBounds.get(0)
                    .replaceAll("\\s.*", "").trim(); // 只取參數名稱部分
            prompt.append("  Good option examples (adapt names to the actual parameter '")
                    .append(exampleParam).append("'):\n");
            prompt.append("    OPT:valid<Param>:Supported range confirmed by user → POSITIVE\n");
            prompt.append("    OPT:<param>OutOfRange:Value exceeds expected upper/lower bound → NEGATIVE_4XX\n");
            prompt.append("    OPT:<param>WrongFormat:Non-numeric value for numeric param → NEGATIVE_4XX\n\n");
        } else {
            prompt.append("  Good option pattern:\n");
            prompt.append("    OPT:validValue:User-confirmed valid range → POSITIVE\n");
            prompt.append("    OPT:outOfRange:Value exceeds bound → NEGATIVE_4XX\n");
            prompt.append("    OPT:wrongFormat:Wrong type for this param → NEGATIVE_4XX\n\n");
        }

        prompt.append("SITUATION B — Query parameter (optional or required, numeric or enum):\n");
        prompt.append("  Ask: What values are valid for this query parameter?\n");
        prompt.append("       Is 0, negative, or missing the param considered valid by this API?\n");
        prompt.append("  Why: APIs often impose implicit constraints not declared in Swagger\n");
        prompt.append("       (e.g. a count param may reject 0 even if Swagger only says 'integer').\n");
        prompt.append("  Options: confirmed valid values → POSITIVE,\n");
        prompt.append("           0/negative/out-of-range → NEGATIVE_4XX if the API rejects them.\n\n");

        prompt.append("SITUATION C — String path parameter (resource identifier, code, name, slug, etc.):\n");
        prompt.append("  Ask: When a value that does NOT exist in the system is provided,\n");
        prompt.append("       what HTTP status does this API return?\n");
        prompt.append("  CRITICAL RULE — this is where LLMs make the most mistakes:\n");
        prompt.append("    - 'Resource not found' ALWAYS returns 404 → tag it NEGATIVE_4XX\n");
        prompt.append("    - HTTP 404 Not Found is a CLIENT error (4xx), NOT a server error (5xx)\n");
        prompt.append("    - NEVER create an option that maps 'not found' or 'non-existent resource' → NEGATIVE_5XX\n");
        prompt.append("    - 5xx (NEGATIVE_5XX) means the SERVER itself crashed — this is caused by\n");
        prompt.append("      infrastructure failures, not by the client sending a wrong value\n");
        prompt.append("  Options MUST be:\n");
        prompt.append("    OPT:notFound404:Non-existent value returns 404 → NEGATIVE_4XX:NEGATIVE_4XX\n");
        prompt.append("    OPT:badFormat400:Malformed value returns 400 → NEGATIVE_4XX:NEGATIVE_4XX\n");
        prompt.append("    OPT:serverError500:Server crashes regardless of input → NEGATIVE_5XX (rare!):NEGATIVE_5XX\n");
        prompt.append("  DO NOT offer 'non-existent resource → 5xx' as a valid option.\n\n");

        prompt.append("SITUATION D — Endpoint path confirmation:\n");
        prompt.append("  Ask: Please confirm that ALL of the endpoint paths listed in 'API CONTEXT' above\n");
        prompt.append("       exist exactly as shown in your API (check spelling, pluralization, version prefix).\n");
        prompt.append("  Why: LLMs sometimes generate plausible-looking paths that don't actually exist.\n");
        prompt.append("       Even small differences (singular vs plural, wrong version prefix) will cause 404.\n");
        prompt.append("  Options:\n");
        prompt.append("    OPT:allCorrect:All listed paths are correct → proceed with all:POSITIVE\n");
        prompt.append("    OPT:someWrong:Some paths are incorrect or missing — user will specify which:POSITIVE\n\n");

        prompt.append("SITUATION E — 5xx server error possibility:\n");
        prompt.append("  Ask: Can any of these endpoints return a 5xx error due to INFRASTRUCTURE failure?\n");
        prompt.append("       (e.g. database unavailable, third-party dependency down, memory pressure)\n");
        prompt.append("  CRITICAL: Do NOT ask about 5xx for 'invalid input' — invalid input causes 4xx, not 5xx.\n");
        prompt.append("  5xx only happens when: database is down, external service fails, server OOM, etc.\n");
        prompt.append("  Default answer: NO 5xx expected unless user explicitly describes a specific failure mode.\n");
        prompt.append("  Options:\n");
        prompt.append("    OPT:no5xx:No 5xx expected — API handles invalid input with 4xx:NEGATIVE_4XX\n");
        prompt.append("    OPT:yes5xx:Server can return 5xx under specific infrastructure failure:NEGATIVE_5XX\n\n");

        prompt.append("=== OPTION DESIGN RULES ===\n");
        prompt.append("Each option (OPT) must:\n");
        prompt.append("  1. Use a SHORT camelCase value field (no spaces): e.g. 'validValue', 'notFound404'\n");
        prompt.append("  2. Have a CLEAR label describing what the user is confirming,\n");
        prompt.append("     including CONCRETE example values when relevant\n");
        prompt.append("  3. Tag exactly ONE EP type: POSITIVE / NEGATIVE_4XX / NEGATIVE_5XX\n\n");

        prompt.append("=== ABSOLUTE PROHIBITIONS ===\n");
        prompt.append("  ❌ NEVER put 'resource not found' / 'non-existent ID' / 'missing resource' in POSITIVE\n");
        prompt.append("  ❌ NEVER put wrong-format values (e.g. letters for a numeric param) in POSITIVE\n");
        prompt.append("  ❌ NEVER tag 'not found (404)' as NEGATIVE_5XX — 404 is always NEGATIVE_4XX\n");
        prompt.append("  ❌ NEVER mix boundary-invalid values with valid values in the same option\n");
        prompt.append("  ❌ NEVER assume extreme boundary values are positive without user confirmation\n\n");

        // ── 原始 Swagger 截略（讓 LLM 可以查閱細節）──────────────────────────
        if (!swaggerContent.isEmpty()) {
            String snip = swaggerContent.length() > 3500
                    ? swaggerContent.substring(0, 3500) + "\n...(truncated)" : swaggerContent;
            prompt.append("=== SWAGGER SPEC (reference) ===\n").append(snip).append("\n\n");
        }
        if (!karateContent.isEmpty()) {
            String snip = karateContent.length() > 1200
                    ? karateContent.substring(0, 1200) + "\n...(truncated)" : karateContent;
            prompt.append("=== CURRENT KARATE SCRIPT (reference) ===\n").append(snip).append("\n\n");
        }

        // ── 輸出格式 ────────────────────────────────────────────────────────────
        prompt.append("=== OUTPUT FORMAT ===\n");
        prompt.append("One question per line. Exactly ").append(targetCount).append(" questions.\n");
        prompt.append("Format: Q<N>|<topic>|<question text>|<hint>|<OPT:val:label:EP_TYPE,...>\n");
        prompt.append("Topics: boundary / invalid / server / path_confirm / query_param\n");
        prompt.append("EP_TYPE must be exactly: POSITIVE / NEGATIVE_4XX / NEGATIVE_5XX\n\n");

        prompt.append("ALWAYS include these question types (adapt to this specific API):\n");
        prompt.append("  1. path_confirm — confirm all endpoint paths are correct (critical)\n");
        if (!ctx.integerParamsWithoutBounds.isEmpty())
            prompt.append("  2. boundary — ask about valid range for: ")
                    .append(String.join(", ", ctx.integerParamsWithoutBounds)).append("\n");
        if (!ctx.queryParams.isEmpty())
            prompt.append("  3. query_param — ask about valid values for: ")
                    .append(String.join(", ", ctx.queryParams)).append("\n");
        if (!ctx.stringPathParams.isEmpty())
            prompt.append("  4. invalid — ask what status non-existent ")
                    .append(String.join(", ", ctx.stringPathParams))
                    .append(" returns (404 vs 400 vs 500)\n");
        prompt.append("  Last. server — ask if any endpoint can return 5xx\n\n");

        prompt.append("NOW generate the ").append(targetCount).append(" questions:\n");

        // ── LLM 呼叫 ─────────────────────────────────────────────────────────
        try {
            System.out.println("  [GlobalQA] Calling LLM for question generation...");
            System.out.println("  [GlobalQA] Context: "
                    + ctx.endpointLines.size() + " endpoints, "
                    + ctx.integerParamsWithoutBounds.size() + " unbounded int params, "
                    + ctx.queryParams.size() + " query params, "
                    + ctx.stringPathParams.size() + " string path params");
            ChatResponse resp = chatModel.call(new Prompt(prompt.toString()));
            String raw = resp.getResult().getOutput().getText().trim();
            System.out.println("  [GPT] Global questions raw length: " + raw.length() + " chars");
            System.out.println("  [GPT] Raw response:\n" + raw);
            return parseQuestions(raw);
        } catch (Exception e) {
            System.err.println("  [GlobalQA] Question generation failed: " + e.getMessage());
            return Collections.emptyList();
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    // v3.2 新增：Swagger 問題素材提取器
    // ────────────────────────────────────────────────────────────────────────

    /**
     * 從 Swagger 提取生成問題時需要的結構化素材。
     *
     * 泛化設計：完全基於 Swagger 資料，不 hardcode 任何 API 特定邏輯。
     * 支援 JSON（OpenAPI 3.x / Swagger 2.x）和 YAML 格式。
     */
    static class ApiContextForQuestions {
        /** "GET /path/{param}" 格式的 endpoint 清單（路徑確認問題用） */
        final List<String> endpointLines = new ArrayList<>();
        /** "paramName on /path (integer, required, no min/max)" — 需要問範圍的整數參數 */
        final List<String> integerParamsWithoutBounds = new ArrayList<>();
        /** "paramName on /path (query, type=integer, optional)" — 需要問合法值的 query 參數 */
        final List<String> queryParams = new ArrayList<>();
        /** "paramName on /path (string, no enum)" — 需要問不存在回傳狀態碼的字串路徑參數 */
        final List<String> stringPathParams = new ArrayList<>();
        /** "paramName: [val1, val2] on /path" — 有 enum 定義的參數（選項可直接列出） */
        final List<String> enumParams = new ArrayList<>();
    }

    private ApiContextForQuestions extractApiContextForQuestions(String swagger) {
        ApiContextForQuestions ctx = new ApiContextForQuestions();
        if (swagger == null || swagger.isEmpty()) return ctx;

        boolean isJson = swagger.trim().startsWith("{");

        if (isJson) {
            extractFromJsonSwagger(swagger, ctx);
        } else {
            extractFromYamlSwagger(swagger, ctx);
        }

        System.out.println("[CTX] Extracted API context for question generation:");
        System.out.println("      endpoints=" + ctx.endpointLines.size()
                + " intNoBounds=" + ctx.integerParamsWithoutBounds.size()
                + " queryParams=" + ctx.queryParams.size()
                + " stringPathParams=" + ctx.stringPathParams.size()
                + " enumParams=" + ctx.enumParams.size());
        return ctx;
    }

    private void extractFromJsonSwagger(String swagger, ApiContextForQuestions ctx) {
        // Extract paths section
        java.util.regex.Matcher pathsM = java.util.regex.Pattern
                .compile("\"paths\"\\s*:\\s*\\{(.*)", java.util.regex.Pattern.DOTALL)
                .matcher(swagger);
        if (!pathsM.find()) return;

        String pathsBlock = pathsM.group(1);

        // Find each path key + its HTTP methods
        java.util.regex.Matcher pathKeyM = java.util.regex.Pattern
                .compile("\"(/[^\"]+)\"\\s*:\\s*\\{").matcher(pathsBlock);

        List<int[]> pathStarts = new ArrayList<>();
        List<String> pathNames = new ArrayList<>();
        while (pathKeyM.find()) {
            pathNames.add(pathKeyM.group(1));
            pathStarts.add(new int[]{ pathKeyM.start(), pathKeyM.end() });
        }

        for (int pi = 0; pi < pathNames.size(); pi++) {
            String path = pathNames.get(pi);
            int startOff = pathStarts.get(pi)[1];
            int endOff = (pi + 1 < pathStarts.size())
                    ? pathStarts.get(pi + 1)[0]
                    : Math.min(startOff + 10000, pathsBlock.length());
            String pathBlock = pathsBlock.substring(startOff, endOff);

            // Find HTTP methods
            java.util.regex.Matcher methodM = java.util.regex.Pattern
                    .compile("\"(get|post|put|delete|patch)\"\\s*:",
                            java.util.regex.Pattern.CASE_INSENSITIVE)
                    .matcher(pathBlock);
            while (methodM.find()) {
                ctx.endpointLines.add(methodM.group(1).toUpperCase() + " " + path);
            }

            // Parse parameters for this path
            // ✅ Fix Bug 15: lazy (.*?) regex stopped at the first ']' inside any
            // nested array (e.g. "enum": [2021, 2022, 2023]), silently truncating the
            // parameters list. Use a bracket-depth counter to find the true closing ']'.
            java.util.regex.Matcher paramStartM = java.util.regex.Pattern
                    .compile("\"parameters\"\\s*:\\s*\\[")
                    .matcher(pathBlock);
            if (!paramStartM.find()) continue;
            int paramArrStart = paramStartM.end();
            int depth = 1;
            int paramArrEnd = paramArrStart;
            while (paramArrEnd < pathBlock.length() && depth > 0) {
                char ch = pathBlock.charAt(paramArrEnd);
                if (ch == '[') depth++;
                else if (ch == ']') depth--;
                paramArrEnd++;
            }
            String paramArr = pathBlock.substring(paramArrStart,
                    depth == 0 ? paramArrEnd - 1 : paramArrEnd);

            // Split by "name":
            java.util.regex.Matcher nameM = java.util.regex.Pattern
                    .compile("\"name\"\\s*:\\s*\"([^\"]+)\"").matcher(paramArr);
            List<int[]> namePos = new ArrayList<>();
            List<String> nameList = new ArrayList<>();
            while (nameM.find()) {
                nameList.add(nameM.group(1));
                namePos.add(new int[]{ nameM.start(), nameM.end() });
            }

            for (int ni = 0; ni < nameList.size(); ni++) {
                String paramName = nameList.get(ni);
                int ps = namePos.get(ni)[0];
                int pe = (ni + 1 < namePos.size()) ? namePos.get(ni + 1)[0] : paramArr.length();
                String pb = paramArr.substring(ps, pe);

                String inVal  = extractJsonStrField(pb, "in");
                String typeVal = extractJsonStrField(pb, "type");
                if (typeVal == null) {
                    // OpenAPI 3.x: schema.type
                    java.util.regex.Matcher sm = java.util.regex.Pattern
                            .compile("\"schema\"[^}]*\"type\"\\s*:\\s*\"([^\"]+)\"")
                            .matcher(pb);
                    if (sm.find()) typeVal = sm.group(1);
                }
                boolean hasMin = pb.contains("\"minimum\"");
                boolean hasMax = pb.contains("\"maximum\"");
                boolean hasEnum = pb.contains("\"enum\"");
                boolean isRequired = pb.matches("(?s).*\"required\"\\s*:\\s*true.*");
                String location = inVal != null ? inVal : "path";

                String descriptor = paramName + " on " + path
                        + " (" + (typeVal != null ? typeVal : "string")
                        + ", " + location + (isRequired ? ", required" : ", optional") + ")";

                if (hasEnum) {
                    // Extract enum values
                    java.util.regex.Matcher em = java.util.regex.Pattern
                            .compile("\"enum\"\\s*:\\s*\\[([^\\]]+)\\]").matcher(pb);
                    String enumVals = em.find() ? em.group(1).replaceAll("\"", "").trim() : "...";
                    ctx.enumParams.add(paramName + " on " + path + " → enum: [" + enumVals + "]");

                } else if ("integer".equalsIgnoreCase(typeVal) || "number".equalsIgnoreCase(typeVal)) {
                    if ("query".equalsIgnoreCase(location)) {
                        ctx.queryParams.add(descriptor);
                    } else if (!hasMin && !hasMax) {
                        ctx.integerParamsWithoutBounds.add(descriptor);
                    }
                } else {
                    // string path param without enum
                    if ("path".equalsIgnoreCase(location)) {
                        ctx.stringPathParams.add(descriptor);
                    } else if ("query".equalsIgnoreCase(location)) {
                        ctx.queryParams.add(descriptor);
                    }
                }
            }
        }
    }

    private void extractFromYamlSwagger(String swagger, ApiContextForQuestions ctx) {
        String[] lines = swagger.split("\n");
        String currentPath = null;
        boolean inParams = false;
        String paramName = null, paramIn = null, paramType = null;
        boolean paramRequired = false;
        boolean hasMin = false, hasMax = false, hasEnum = false;

        for (String line : lines) {
            String trimmed = line.trim();
            int indent = line.length() - line.stripLeading().length();

            // Detect HTTP method lines (gives us endpoint)
            if (currentPath != null && indent == 4
                    && trimmed.matches("(get|post|put|delete|patch):\\s*")) {
                ctx.endpointLines.add(trimmed.replace(":", "").toUpperCase() + " " + currentPath);
            }

            // Detect path key (2-space indent, starts with /)
            if (indent == 2 && trimmed.startsWith("/") && trimmed.endsWith(":")) {
                // flush pending param
                flushYamlParam(currentPath, paramName, paramIn, paramType,
                        paramRequired, hasMin, hasMax, hasEnum, ctx);
                currentPath = trimmed.substring(0, trimmed.length() - 1);
                inParams = false; paramName = null;
                continue;
            }
            if (currentPath == null) continue;

            if (trimmed.equals("parameters:")) { inParams = true; continue; }
            if (inParams && indent <= 4 && !trimmed.startsWith("-")
                    && !trimmed.startsWith("name") && !trimmed.startsWith("in")
                    && !trimmed.startsWith("required") && !trimmed.startsWith("type")
                    && !trimmed.startsWith("minimum") && !trimmed.startsWith("maximum")
                    && !trimmed.startsWith("enum") && !trimmed.startsWith("schema")
                    && !trimmed.isEmpty()) {
                flushYamlParam(currentPath, paramName, paramIn, paramType,
                        paramRequired, hasMin, hasMax, hasEnum, ctx);
                paramName = null; inParams = false; continue;
            }
            if (!inParams) continue;

            if (trimmed.startsWith("- name:") || trimmed.startsWith("-name:")) {
                flushYamlParam(currentPath, paramName, paramIn, paramType,
                        paramRequired, hasMin, hasMax, hasEnum, ctx);
                paramName = trimmed.replaceFirst(".*name:\\s*", "").trim();
                paramIn = null; paramType = null; paramRequired = false;
                hasMin = false; hasMax = false; hasEnum = false;
            } else if (trimmed.startsWith("name:")) {
                paramName = trimmed.replaceFirst("name:\\s*", "").trim();
            } else if (trimmed.startsWith("in:")) {
                paramIn = trimmed.replaceFirst("in:\\s*", "").trim();
            } else if (trimmed.startsWith("required:")) {
                paramRequired = trimmed.contains("true");
            } else if (trimmed.startsWith("type:")) {
                paramType = trimmed.replaceFirst("type:\\s*", "").trim();
            } else if (trimmed.startsWith("minimum:")) {
                hasMin = true;
            } else if (trimmed.startsWith("maximum:")) {
                hasMax = true;
            } else if (trimmed.startsWith("enum:")) {
                hasEnum = true;
            }
        }
        flushYamlParam(currentPath, paramName, paramIn, paramType,
                paramRequired, hasMin, hasMax, hasEnum, ctx);
    }

    /** YAML 解析輔助：把當前參數存入正確的 context 列表 */
    private void flushYamlParam(String path, String name, String in, String type,
                                boolean required, boolean hasMin, boolean hasMax,
                                boolean hasEnum, ApiContextForQuestions ctx) {
        if (name == null || path == null) return;
        String location = in != null ? in : "path";
        String descriptor = name + " on " + path
                + " (" + (type != null ? type : "string")
                + ", " + location + (required ? ", required" : ", optional") + ")";

        if (hasEnum) {
            ctx.enumParams.add(name + " on " + path + " → enum (values in Swagger)");
        } else if ("integer".equalsIgnoreCase(type) || "number".equalsIgnoreCase(type)) {
            if ("query".equalsIgnoreCase(location)) {
                ctx.queryParams.add(descriptor);
            } else if (!hasMin && !hasMax) {
                ctx.integerParamsWithoutBounds.add(descriptor);
            }
        } else {
            if ("path".equalsIgnoreCase(location)) {
                ctx.stringPathParams.add(descriptor);
            } else if ("query".equalsIgnoreCase(location)) {
                ctx.queryParams.add(descriptor);
            }
        }
    }

    /** JSON 字串欄位提取輔助 */
    private String extractJsonStrField(String block, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"" + key + "\"\\s*:\\s*\"([^\"]+)\"").matcher(block);
        return m.find() ? m.group(1) : null;
    }
    /**
     * 輸出格式（每組以 === 分隔）：
     *   ENDPOINT|GET|/breed/{breed}/images
     *   Q1|boundary|breed 參數是否有長度限制？|確認邊界值|OPT:valid:合法品種:POSITIVE,...
     *   Q2|invalid|傳入不存在的 breed 時 API 回傳什麼？||OPT:404:不存在→404:NEGATIVE_4XX,...
     *   ===
     *   ENDPOINT|GET|/breeds/list/all
     *   Q1|business|結果為空時回傳 200 還是 204？||OPT:200:永遠200:POSITIVE,...
     *   ===
     */
    private List<EndpointQuestionGroup> generateEndpointGroupedQuestions(
            String karateContent, String swaggerContent, String odgContent,
            int maxQuestionsPerEndpoint) {

        String qCountStr = (maxQuestionsPerEndpoint <= 0) ? "2~3" : String.valueOf(maxQuestionsPerEndpoint);

        StringBuilder prompt = new StringBuilder();
        prompt.append("你是 API 測試設計專家。根據以下 Swagger 規格，為每個 API Endpoint 分別生成 ")
                .append(qCountStr).append(" 個問題。\n");
        prompt.append("目的：幫助確認每個 Endpoint 的等價劃分邊界值，決定要生成哪幾種 Scenario。\n\n");

        prompt.append("【等價劃分原則】\n");
        prompt.append("每個 Endpoint 最多生成三種獨立 Scenario（各自使用不同斷言，絕對不可混合）：\n");
        prompt.append("  POSITIVE     → 合法輸入，斷言：match [200, 201, 202, 204] contains responseStatus\n");
        prompt.append("  NEGATIVE_4XX → 用戶端錯誤，斷言：match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus\n");
        prompt.append("  NEGATIVE_5XX → 伺服器錯誤，斷言：match [500, 502, 503] contains responseStatus\n");
        prompt.append("  ❌ 禁止在一個 Scenario 中混合 4xx 和 5xx\n\n");

        prompt.append("【問題設計原則】\n");
        prompt.append("  boundary 類：邊界值（min/max/臨界）\n");
        prompt.append("  invalid 類：哪些輸入會觸發 4xx（格式錯誤 / 不存在 / 超出範圍）\n");
        prompt.append("  server 類：是否存在會觸發 5xx 的情境\n");
        prompt.append("  business 類：API 業務規則（空結果 204 vs 200、成功 201 vs 200 等）\n\n");

        // ── Swagger：先提取路徑列表（精簡摘要），再附上完整規格（截略）──────
        // 這樣即使 Swagger 很大，LLM 也能看到所有 Endpoint 名稱
        if (!swaggerContent.isEmpty()) {
            String pathsSummary = extractPathsSummary(swaggerContent);
            prompt.append("[API Endpoint 列表（完整）]\n").append(pathsSummary).append("\n\n");

            // 完整 Swagger 附上，但較大時只截略不影響路徑清單
            String snip = swaggerContent.length() > 6000
                    ? swaggerContent.substring(0, 6000) + "\n...(規格截略，以上 Endpoint 列表為準)" : swaggerContent;
            prompt.append("[Swagger 完整規格（供問題設計參考）]\n").append(snip).append("\n\n");
        }
        if (!odgContent.isEmpty())
            prompt.append("[ODG 操作描述]\n").append(odgContent).append("\n\n");
        if (!karateContent.isEmpty()) {
            String snip = karateContent.length() > 1500
                    ? karateContent.substring(0, 1500) + "\n...(截略)" : karateContent;
            prompt.append("[目前 Karate 腳本（參考用）]\n").append(snip).append("\n\n");
        }

        prompt.append("[輸出格式] 針對【API Endpoint 列表】中的每一個 Endpoint 都要輸出一組，以 === 分隔：\n");
        prompt.append("ENDPOINT|METHOD|/actual/path/{param}\n");
        prompt.append("Q1|topic|問題文字|提示|OPT:值:說明:EP類型,...\n");
        prompt.append("Q2|topic|問題文字|提示|OPT:值:說明:EP類型,...\n");
        prompt.append("===\n");
        prompt.append("EP 類型只能是：POSITIVE / NEGATIVE_4XX / NEGATIVE_5XX\n");
        prompt.append("OPT 欄可留空，但第 5 個 | 要保留（格式：Q1|topic|text|hint|）\n");
        prompt.append("⚠️ 必須為每個 Endpoint 各自輸出一組，不能只輸出部分 Endpoint\n\n");

        // 通用格式示意（不綁特定 API）
        prompt.append("[輸出格式示意]\n");
        prompt.append("ENDPOINT|GET|/{resourceType}/{resourceId}\n");
        prompt.append("Q1|invalid|傳入不存在的 {resourceId} 時 API 回傳什麼狀態碼？|查看 Swagger responses|OPT:notFound:不存在→404:NEGATIVE_4XX,OPT:badFormat:格式錯誤→400:NEGATIVE_4XX\n");
        prompt.append("Q2|boundary|{resourceId} 參數是否有長度或格式限制？|查看 Swagger schema|OPT:validMin:最短合法值:POSITIVE,OPT:tooLong:超過最大長度:NEGATIVE_4XX\n");
        prompt.append("===\n");
        prompt.append("ENDPOINT|GET|/resources\n");
        prompt.append("Q1|business|此 Endpoint 結果為空時回傳 200（含空陣列）還是 204？||OPT:200:永遠200:POSITIVE,OPT:204:空時204:POSITIVE\n");
        prompt.append("===\n\n");
        prompt.append("現在請根據上方【API Endpoint 列表】，為每個 Endpoint 生成問題：\n");

        try {
            ChatResponse resp = chatModel.call(new Prompt(prompt.toString()));
            String raw = resp.getResult().getOutput().getText().trim();
            System.out.println("  [GPT] 分組問題原始回應長度: " + raw.length() + " 字元");
            return parseEndpointGroupedQuestions(raw);
        } catch (Exception e) {
            System.err.println("  [v3.0] 分組問題生成失敗: " + e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * 從 Swagger JSON/YAML 中提取所有路徑列表摘要，確保 LLM 能看到全部 Endpoint。
     * 輸出格式：METHOD /path\nMETHOD /path\n...（每行一個）
     */
    private String extractPathsSummary(String swaggerContent) {
        StringBuilder sb = new StringBuilder();
        // 從 "paths": { "/xxx": { "get": {...}, "post": {...} } } 結構提取
        java.util.regex.Matcher pathMatcher =
                java.util.regex.Pattern.compile(
                                "\"(/[^\"]+)\"\\s*:\\s*\\{[^}]*\"(get|post|put|delete|patch)\"",
                                java.util.regex.Pattern.CASE_INSENSITIVE)
                        .matcher(swaggerContent);
        Set<String> seen = new LinkedHashSet<>();
        while (pathMatcher.find()) {
            String entry = pathMatcher.group(2).toUpperCase() + " " + pathMatcher.group(1);
            if (seen.add(entry)) sb.append(entry).append("\n");
        }
        // YAML 格式備援（paths: 下的縮排路徑 + HTTP methods）
        if (sb.length() == 0) {
            // ✅ Fix Bug 17: previous YAML fallback labelled every path as "GET", losing
            // POST / PUT / DELETE / PATCH endpoints entirely.
            // New strategy: find path lines (2-space indent + /…:) then scan the lines
            // immediately below for HTTP method keywords (4-space indent + method:).
            String[] yamlLines = swaggerContent.split("\n");
            String currentYamlPath = null;
            java.util.regex.Pattern pathLineP =
                    java.util.regex.Pattern.compile("^  (/[^:\\s]+)\\s*:");
            java.util.regex.Pattern methodLineP =
                    java.util.regex.Pattern.compile(
                            "^    (get|post|put|delete|patch)\\s*:",
                            java.util.regex.Pattern.CASE_INSENSITIVE);
            for (String yamlLine : yamlLines) {
                java.util.regex.Matcher pm = pathLineP.matcher(yamlLine);
                if (pm.find()) {
                    currentYamlPath = pm.group(1).trim();
                    continue;
                }
                if (currentYamlPath != null) {
                    java.util.regex.Matcher mm = methodLineP.matcher(yamlLine);
                    if (mm.find()) {
                        String entry = mm.group(1).toUpperCase() + " " + currentYamlPath;
                        if (seen.add(entry)) sb.append(entry).append("\n");
                    } else if (!yamlLine.startsWith("  ") && !yamlLine.isBlank()) {
                        // exited the path block
                        currentYamlPath = null;
                    }
                }
            }
        }
        return sb.length() > 0 ? sb.toString().trim()
                : "(無法從 Swagger 提取路徑，請依規格內容判斷)";
    }

    /** 解析 LLM 回傳的 Endpoint 分組問題格式 */
    private List<EndpointQuestionGroup> parseEndpointGroupedQuestions(String raw) {
        List<EndpointQuestionGroup> result = new ArrayList<>();

        // 支援 === 和 ---  兩種分隔符號（LLM 有時會混用）
        String[] blocks = raw.split("(?m)^(===|---)\\s*$");

        for (String block : blocks) {
            List<String> lines = Arrays.stream(block.split("\n"))
                    .map(String::trim).filter(l -> !l.isEmpty())
                    .collect(java.util.stream.Collectors.toList());
            if (lines.isEmpty()) continue;

            // 找 ENDPOINT| 行
            String method = "GET", path = "/unknown";
            int qStart = 0;
            boolean foundEndpoint = false;
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                if (line.startsWith("ENDPOINT|")) {
                    String[] ep = line.split("\\|", 3);
                    if (ep.length >= 3) {
                        method = ep[1].trim().toUpperCase();
                        path   = ep[2].trim();
                    } else if (ep.length == 2) {
                        // ENDPOINT|METHOD /path 格式（LLM 有時省略第二個 |）
                        String[] mp = ep[1].trim().split("\\s+", 2);
                        if (mp.length == 2) { method = mp[0].toUpperCase(); path = mp[1]; }
                    }
                    qStart = i + 1;
                    foundEndpoint = true;
                    break;
                }
            }
            if (!foundEndpoint) {
                System.out.printf("  [Parse] 跳過不含 ENDPOINT 的區塊（前20字）: %s%n",
                        block.substring(0, Math.min(20, block.length())).replace("\n", "↵"));
                continue;
            }

            // 解析問題
            StringBuilder qLines = new StringBuilder();
            for (int i = qStart; i < lines.size(); i++)
                qLines.append(lines.get(i)).append("\n");

            List<Question> questions = parseQuestions(qLines.toString());
            if (!questions.isEmpty()) {
                result.add(new EndpointQuestionGroup(method, path, questions));
                System.out.printf("  [Parse] Endpoint: %s %s → %d 個問題%n",
                        method, path, questions.size());
            } else {
                System.out.printf("  [Parse] Endpoint: %s %s → 0 個問題（跳過）%n", method, path);
            }
        }

        System.out.printf("  [Parse] 解析出 %d 個 Endpoint 問題群組%n", result.size());
        return result;
    }

    /** 等待前端逐 Endpoint 回答完畢（EndpointQaSession） */
    private boolean waitForEndpointQa(EndpointQaSession session, int timeoutSec) {
        long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
        int elapsed = 0;
        while (System.currentTimeMillis() < deadline) {
            if (session.isAllGroupsDone()) return true;
            try {
                Thread.sleep(2000);
                elapsed += 2;
                if (elapsed % 30 == 0)
                    System.out.printf("  [Wait] 已等 %d 秒，目前進度 %d/%d 個 Endpoint%n",
                            elapsed, session.currentGroupIndex, session.groups.size());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return session.isAllGroupsDone();
    }

    /** 對未回答的問題填入預設值 */
    private void fillDefaultEndpointAnswers(EndpointQaSession session) {
        for (int i = session.currentGroupIndex; i < session.groups.size(); i++) {
            EndpointQuestionGroup g = session.groups.get(i);
            Map<String, String> ans = session.groupAnswers.get(i);
            for (Question q : g.questions)
                ans.putIfAbsent(q.id, "[使用者未回答，依 Swagger 規格預設]");
        }
        session.currentGroupIndex = session.groups.size();
    }

    /**
     * LLM 分析所有回答，為每個 Endpoint 判斷要生成哪幾個 Scenario（2xx / 4xx / 5xx）。
     *
     * 輸出格式（每個 Endpoint 一塊，以 --- 分隔）：
     *   ENDPOINT|GET /breed/{breed}/images
     *   REASONING|因為有不存在的 breed 會 404，且有長度限制會 400，5xx 不太可能
     *   GROUP|POSITIVE|retriever,bulldog,hound|valid breed names
     *   GROUP|NEGATIVE_4XX|nonexistentbreed,,!@#$%,aaa...200字|invalid breed input
     *   ---
     */
    private List<ScenarioPlanForEndpoint> judgeScenarioPlans(
            List<EndpointQuestionGroup> groups,
            List<Map<String, String>> groupAnswers,
            String swaggerContent) {

        StringBuilder prompt = new StringBuilder();
        prompt.append("你是 Karate 測試計畫專家。根據使用者對每個 API Endpoint 的回答，\n");
        prompt.append("判斷每個 Endpoint 應該生成哪幾種獨立的 Scenario，並給出具體的 Examples 值。\n\n");

        prompt.append("【斷言規則（每種等價類別必須各自獨立 Scenario，不可混合）】\n");
        prompt.append("  POSITIVE     → Then match [200, 201, 202, 204] contains responseStatus\n");
        prompt.append("  NEGATIVE_4XX → Then match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus\n");
        prompt.append("  NEGATIVE_5XX → Then match [500, 502, 503] contains responseStatus\n");
        prompt.append("  ❌ 同一個 Scenario 絕對不能同時含有 4xx 和 5xx 的 Examples\n\n");

        prompt.append("【使用者問答記錄】\n\n");
        for (int i = 0; i < groups.size(); i++) {
            EndpointQuestionGroup g   = groups.get(i);
            Map<String, String> ans   = i < groupAnswers.size()
                    ? groupAnswers.get(i) : new LinkedHashMap<>();
            prompt.append("Endpoint: ").append(g.endpointKey).append("\n");
            for (Question q : g.questions) {
                String a = ans.getOrDefault(q.id, "(未回答)");
                prompt.append("  Q(").append(q.topic).append("): ").append(q.text).append("\n");
                prompt.append("  A: ").append(a).append("\n");
            }
            prompt.append("\n");
        }

        if (!swaggerContent.isEmpty()) {
            String snip = swaggerContent.length() > 2000
                    ? swaggerContent.substring(0, 2000) + "\n...(截略)" : swaggerContent;
            prompt.append("[Swagger 規格（參考）]\n").append(snip).append("\n\n");
        }

        prompt.append("[輸出格式] 每個 Endpoint 一塊，以 --- 分隔：\n");
        prompt.append("ENDPOINT|METHOD /path\n");
        prompt.append("REASONING|一句話說明判斷理由\n");
        prompt.append("GROUP|EP類型|example1,example2,...|Scenario 名稱後綴\n");
        prompt.append("（可有 1~3 個 GROUP 行，視需要而定）\n");
        prompt.append("---\n\n");

        prompt.append("╔══════════════════════════════════════════════════════════════╗\n");
        prompt.append("║  ★ 強制 Examples 最低數量（最重要規則，必須達到）           ║\n");
        prompt.append("╚══════════════════════════════════════════════════════════════╝\n\n");

        prompt.append("有路徑參數的端點（path 含 {}）：\n");
        prompt.append("  POSITIVE GROUP：examples 欄位必須至少 10 個值（逗號分隔）\n");
        prompt.append("    必須覆蓋：\n");
        prompt.append("      ① 2~3 個最典型的正常輸入\n");
        prompt.append("      ② 邊界值下界（最小合法值）\n");
        prompt.append("      ③ 邊界值上界（最大合法值）\n");
        prompt.append("      ④ 大小寫不同的合法變體（如 us, US, Us）\n");
        prompt.append("      ⑤ 不同的有效資料樣本（不同 country code / ID / 年份 / 名稱）\n");
        prompt.append("      ⑥ 中間值（非邊界的普通合法值）\n");
        prompt.append("      → 合計必須 ≥ 10 個值，不足則繼續補充直到 10 個以上\n\n");
        prompt.append("  NEGATIVE_4XX GROUP：examples 欄位必須至少 5 個值（逗號分隔）\n");
        prompt.append("    必須覆蓋（各至少 1 個）：\n");
        prompt.append("      ① 不存在的資源識別碼（如 nonexistentXX, unknownval）→ 404\n");
        prompt.append("      ② 格式錯誤（如純數字當字串碼，或字母當數字參數）→ 400/422\n");
        prompt.append("      ③ 超出範圍（如 year=1800, year=9999, year=abcde）→ 400/422\n");
        prompt.append("      ④ 特殊字元（用 URL-safe 的無效組合：如 ZZZZ, 0000, XX99）→ 400/404\n");
        prompt.append("      ⑤ 明顯不合規格的長字串（averylongstringexceedingnormallimit）→ 400\n");
        prompt.append("      → 合計必須 ≥ 5 個值，不足則繼續補充直到 5 個以上\n\n");

        prompt.append("固定路徑端點（path 無 {}）：\n");
        prompt.append("  只生成一個 POSITIVE GROUP，examples 欄位填 (none)（不使用 Outline）\n\n");

        prompt.append("[其他規則]\n");
        prompt.append("  - 如果使用者說「不太可能」5xx，就不加 NEGATIVE_5XX 的 GROUP\n");
        prompt.append("  - examples 用逗號分隔，所有值必須是能組成合法 URL 的純英文/數字字串\n");
        prompt.append("  - ❌ 禁止：''（空字串）、!@#$%（特殊符號）、任何 JS 運算式\n");
        prompt.append("  - ❌ 禁止空格出現在 example 值內（URL path segment 不允許空格）\n");
        prompt.append("  - 超長字串直接拼英文：averylongstringexceedingnormallimitfortest\n");
        prompt.append("  - POSITIVE 的 examples 只放合法值；NEGATIVE_4XX 只放無效值\n");
        prompt.append("  - ❌ 禁止 POSITIVE examples 少於 10 個（有路徑參數的端點）\n");
        prompt.append("  - ❌ 禁止 NEGATIVE_4XX examples 少於 5 個\n\n");

        prompt.append("[範例輸出]\n");
        prompt.append("ENDPOINT|GET /country/{countryCode}\n");
        prompt.append("REASONING|countryCode 合法時 200，不存在或格式錯誤時 404/400，5xx 不太可能\n");
        prompt.append("GROUP|POSITIVE|US,DE,JP,GB,FR,CA,AU,TW,KR,BR,IN,MX,IT,ES,CN|valid country codes\n");
        prompt.append("GROUP|NEGATIVE_4XX|XX,ZZ,countryCode,abc,123,invalidcode,ZZZZ,A0,D3,averylongstringexceedinglimit|invalid country code (not found / bad format)\n");
        prompt.append("---\n");
        prompt.append("ENDPOINT|GET /items\n");
        prompt.append("REASONING|無路徑參數，永遠 200，不需要負向 Scenario\n");
        prompt.append("GROUP|POSITIVE|(none)|list all items\n");
        prompt.append("---\n");

        try {
            ChatResponse resp = chatModel.call(new Prompt(prompt.toString()));
            String raw = resp.getResult().getOutput().getText().trim();
            System.out.println("  [GPT] Scenario 計畫回應長度: " + raw.length() + " 字元");
            return parseScenarioPlans(raw);
        } catch (Exception e) {
            System.err.println("  [v3.0] Scenario 計畫判斷失敗: " + e.getMessage());
            return buildDefaultPlans(groups);
        }
    }

    /** 解析 LLM 輸出的 Scenario 計畫 */
    private List<ScenarioPlanForEndpoint> parseScenarioPlans(String raw) {
        List<ScenarioPlanForEndpoint> plans = new ArrayList<>();
        String[] blocks = raw.split("(?m)^---\\s*$");

        for (String block : blocks) {
            List<String> lines = Arrays.stream(block.split("\n"))
                    .map(String::trim).filter(l -> !l.isEmpty())
                    .collect(java.util.stream.Collectors.toList());
            if (lines.isEmpty()) continue;

            String endpointKey = "";
            String reasoning   = "";
            List<ScenarioGroup> scenarioGroups = new ArrayList<>();

            for (String line : lines) {
                if (line.startsWith("ENDPOINT|")) {
                    endpointKey = line.substring("ENDPOINT|".length()).trim();
                } else if (line.startsWith("REASONING|")) {
                    reasoning = line.substring("REASONING|".length()).trim();
                } else if (line.startsWith("GROUP|")) {
                    String[] parts = line.split("\\|", 4);
                    if (parts.length < 4) continue;
                    try {
                        EpType epType = EpType.valueOf(parts[1].trim());
                        String assertion = epTypeToAssertionString(epType);
                        String examplesRaw = parts[2].trim();
                        List<String> examples = "(none)".equals(examplesRaw)
                                ? new ArrayList<>()
                                : Arrays.asList(examplesRaw.split(","));
                        // 過濾 examples，移除含空格或空字串的值
                        examples = examples.stream()
                                .map(String::trim)
                                .filter(v -> !v.isEmpty() && !v.contains(" ") && !v.equals("''"))
                                .collect(java.util.stream.Collectors.toList());
                        String nameHint = parts[3].trim();
                        scenarioGroups.add(new ScenarioGroup(epType, assertion, examples, nameHint));
                        System.out.printf("    [Plan] %s → %s (%d examples)%n",
                                endpointKey, epType, examples.size());
                    } catch (IllegalArgumentException ignored) {
                        System.err.println("  [Parse] 未知 EP 類型: " + parts[1]);
                    }
                }
            }

            if (!endpointKey.isEmpty() && !scenarioGroups.isEmpty()) {
                // ── 驗證並補充 examples 數量 ─────────────────────────────────
                boolean hasPathParam = endpointKey.contains("{");
                List<ScenarioGroup> validatedGroups = enforceMinimumExamples(scenarioGroups, hasPathParam);
                plans.add(new ScenarioPlanForEndpoint(endpointKey, validatedGroups, reasoning));
            }
        }
        return plans;
    }

    /**
     * 強制每個 ScenarioGroup 達到最低 Examples 數量要求。
     *
     * 規則：
     *   POSITIVE     → 有路徑參數時至少 10 筆；無路徑參數的固定路徑維持 (none)
     *   NEGATIVE_4XX → 至少 5 筆
     *   NEGATIVE_5XX → 至少 3 筆
     *
     * 當 LLM 給的數量不足時，自動從對應的預設值池補充，並印出警告。
     */
    private List<ScenarioGroup> enforceMinimumExamples(
            List<ScenarioGroup> groups, boolean hasPathParam) {

        List<ScenarioGroup> result = new ArrayList<>();

        for (ScenarioGroup g : groups) {
            List<String> examples = new ArrayList<>(g.exampleValues);

            if (g.epType == EpType.POSITIVE && hasPathParam) {
                int needed = 10 - examples.size();
                if (needed > 0) {
                    System.out.printf("    [EnforceMin] POSITIVE examples 不足 10（現有 %d），補充 %d 筆%n",
                            examples.size(), needed);
                    List<String> posPool = new ArrayList<>(Arrays.asList(
                            "defaultVal1", "defaultVal2", "defaultVal3",
                            "defaultVal4", "defaultVal5", "defaultVal6",
                            "defaultVal7", "defaultVal8", "defaultVal9", "defaultVal10",
                            "defaultVal11", "defaultVal12"
                    ));
                    // 從 pool 中補充，跳過已有的值
                    for (String candidate : posPool) {
                        if (needed <= 0) break;
                        if (!examples.contains(candidate)) {
                            examples.add(candidate);
                            needed--;
                        }
                    }
                }
                result.add(new ScenarioGroup(g.epType, g.karateAssertion,
                        examples, g.scenarioNameHint));

            } else if (g.epType == EpType.NEGATIVE_4XX) {
                int needed = 5 - examples.size();
                if (needed > 0) {
                    System.out.printf("    [EnforceMin] NEGATIVE_4XX examples 不足 5（現有 %d），補充 %d 筆%n",
                            examples.size(), needed);
                    List<String> negPool = new ArrayList<>(Arrays.asList(
                            "nonexistentvalue",
                            "invalidname",
                            "ZZZZ",
                            "averylongstringexceedingnormallimitfortest",
                            "badformat123",
                            "XX99",
                            "00000"
                    ));
                    for (String candidate : negPool) {
                        if (needed <= 0) break;
                        if (!examples.contains(candidate)) {
                            examples.add(candidate);
                            needed--;
                        }
                    }
                }
                result.add(new ScenarioGroup(g.epType, g.karateAssertion,
                        examples, g.scenarioNameHint));

            } else if (g.epType == EpType.NEGATIVE_5XX) {
                int needed = 3 - examples.size();
                if (needed > 0) {
                    System.out.printf("    [EnforceMin] NEGATIVE_5XX examples 不足 3（現有 %d），補充 %d 筆%n",
                            examples.size(), needed);
                    List<String> pool5xx = new ArrayList<>(Arrays.asList(
                            "triggerServerError1", "triggerServerError2", "triggerServerError3"
                    ));
                    for (String candidate : pool5xx) {
                        if (needed <= 0) break;
                        if (!examples.contains(candidate)) {
                            examples.add(candidate);
                            needed--;
                        }
                    }
                }
                result.add(new ScenarioGroup(g.epType, g.karateAssertion,
                        examples, g.scenarioNameHint));

            } else {
                // POSITIVE 且無路徑參數：保持原樣（不需要 Outline）
                result.add(g);
            }
        }
        return result;
    }

    /** Fallback：LLM 失敗時用預設計畫（POSITIVE + NEGATIVE_4XX），強制達到最低 Examples 數量 */
    private List<ScenarioPlanForEndpoint> buildDefaultPlans(List<EndpointQuestionGroup> groups) {
        List<ScenarioPlanForEndpoint> plans = new ArrayList<>();
        for (EndpointQuestionGroup g : groups) {
            List<ScenarioGroup> sGroups = new ArrayList<>();

            // ── 正向：最少 10 筆預設 Examples ────────────────────────────────
            List<String> positiveExamples = new ArrayList<>(Arrays.asList(
                    "value1", "value2", "value3", "value4", "value5",
                    "value6", "value7", "value8", "value9", "value10"
            ));
            sGroups.add(new ScenarioGroup(EpType.POSITIVE,
                    epTypeToAssertionString(EpType.POSITIVE),
                    positiveExamples, "valid input"));

            // ── 4xx 負向：有路徑參數才生成，最少 5 筆 ────────────────────────
            boolean hasPathParam = g.path.contains("{");
            if (hasPathParam) {
                List<String> negativeExamples = new ArrayList<>(Arrays.asList(
                        "nonexistentvalue",
                        "invalidname",
                        "12345",
                        "averylongstringexceedingnormallimitfortest",
                        "ZZZZ"
                ));
                sGroups.add(new ScenarioGroup(EpType.NEGATIVE_4XX,
                        epTypeToAssertionString(EpType.NEGATIVE_4XX),
                        negativeExamples, "invalid input (not found / bad format)"));
            }
            plans.add(new ScenarioPlanForEndpoint(g.endpointKey, sGroups, "預設計畫"));
        }
        return plans;
    }

    /** EpType → Karate 斷言字串 */
    private String epTypeToAssertionString(EpType epType) {
        return switch (epType) {
            case POSITIVE     -> STATUS_POSITIVE;
            case NEGATIVE_4XX -> STATUS_NEG_4XX;
            case NEGATIVE_5XX -> STATUS_NEG_5XX;
        };
    }

    // ── v3.0 Session 管理（供 Controller 呼叫）────────────────────────────

    /** 取得 EndpointQaSession（前端輪詢當前問題群組用） */
    public static EndpointQaSession getEndpointQaSession(String sessionId) {
        return EP_QA_SESSION_STORE.get(sessionId);
    }

    /**
     * 前端提交當前 Endpoint 的回答。
     * 收到所有必填問題的回答後自動推進到下一個 Endpoint。
     *
     * @param sessionId   Session ID
     * @param groupIndex  當前 Endpoint 的 index
     * @param questionId  問題 ID（如 Q1）
     * @param answerText  包含 EP 類別標記的答案文字
     * @return true = 此群組已完成（自動切換到下一個 Endpoint）
     */
    public static boolean submitEndpointAnswer(String sessionId, int groupIndex,
                                               String questionId, String answerText) {
        EndpointQaSession session = EP_QA_SESSION_STORE.get(sessionId);
        if (session == null) return false;

        if (groupIndex < 0 || groupIndex >= session.groups.size()) return false;
        session.groupAnswers.get(groupIndex).put(questionId, answerText);

        // 檢查此 Endpoint 的必填問題是否都回答完了
        EndpointQuestionGroup g = session.groups.get(groupIndex);
        boolean groupDone = g.questions.stream()
                .filter(q -> q.required)
                .allMatch(q -> session.groupAnswers.get(groupIndex).containsKey(q.id));

        if (groupDone && groupIndex == session.currentGroupIndex) {
            session.currentGroupIndex++;
            System.out.printf("  [v3.0] Endpoint #%d (%s) 問答完成，進入 #%d%n",
                    groupIndex, g.endpointKey, session.currentGroupIndex);
        }
        return groupDone;
    }

    /** 跳過當前 Endpoint，直接推進到下一個 */
    public static void skipEndpointGroup(String sessionId, int groupIndex) {
        EndpointQaSession session = EP_QA_SESSION_STORE.get(sessionId);
        if (session == null) return;
        // 填入預設答案
        if (groupIndex < session.groups.size()) {
            EndpointQuestionGroup g = session.groups.get(groupIndex);
            Map<String, String> ans = session.groupAnswers.get(groupIndex);
            g.questions.forEach(q -> ans.putIfAbsent(q.id, "[跳過]"));
        }
        if (groupIndex == session.currentGroupIndex)
            session.currentGroupIndex++;
    }

    /** 跳過所有剩餘 Endpoint */
    public static void skipAllEndpointGroups(String sessionId) {
        EndpointQaSession session = EP_QA_SESSION_STORE.get(sessionId);
        if (session == null) return;
        session.currentGroupIndex = session.groups.size();
    }

    public void pushChecklistMessage(String sessionId, String message) {
        CHECKLIST_MESSAGE_STORE
                .computeIfAbsent(sessionId, id -> new java.util.concurrent.LinkedBlockingQueue<>())
                .offer(message);
        System.out.println("  [Checklist] 已推送清單訊息至 Session: " + sessionId
                + "（長度: " + message.length() + " 字元）");
    }

    public String pollChecklistAnswer(String sessionId) {
        Queue<String> queue = CHECKLIST_MESSAGE_STORE.get(sessionId);
        if (queue == null) return null;

        String msg = queue.poll();
        if (msg == null) return null;

        if (msg.startsWith("CHECKLIST_SELECTION|")) {
            System.out.println("  [Checklist] 取到前端勾選結果 (Session: " + sessionId + "): " + msg);
            return msg;
        }
        queue.offer(msg);
        return null;
    }

    public static void submitChecklistSelection(String sessionId, String selection) {
        String message = "CHECKLIST_SELECTION|" + (selection == null ? "NONE" : selection.trim());
        CHECKLIST_MESSAGE_STORE
                .computeIfAbsent(sessionId, id -> new java.util.concurrent.LinkedBlockingQueue<>())
                .offer(message);
        System.out.println("  [Checklist] 收到前端勾選結果 (Session: " + sessionId + "): " + message);
    }

    public static String pollChecklistMessage(String sessionId) {
        Queue<String> queue = CHECKLIST_MESSAGE_STORE.get(sessionId);
        if (queue == null) return null;

        String msg = queue.poll();
        if (msg == null) return null;

        if (msg.startsWith("CHECKLIST|")) {
            return msg;
        }
        queue.offer(msg);
        return null;
    }

    public static void clearChecklistMessages(String sessionId) {
        CHECKLIST_MESSAGE_STORE.remove(sessionId);
    }

    // ────────────────────────────────────────────────────────────────────────
    // 問題生成（LLM）
    // ────────────────────────────────────────────────────────────────────────

    /**
     * 讓 LLM 根據 Swagger + odg + 目前腳本，生成 3~5 個關鍵問題。
     *
     * v2.0：問題格式擴充，每題可附帶預設選項供前端 checkbox 渲染：
     *   Q1|boundary|問題文字|提示|OPT:value1:label1:POSITIVE,OPT:value2:label2:NEGATIVE_4XX
     */
    private List<Question> generateQuestions(String karateContent,
                                             String swaggerContent, String odgContent) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("你是一個 API 測試專家。根據以下資料，生成 3~5 個最重要的問題，\n");
        prompt.append("幫助確認 Karate 測試腳本的等價劃分邊界值和負向案例。\n\n");

        prompt.append("【重要：等價劃分斷言規則】\n");
        prompt.append("負向測試必須分為兩個不同的等價類別，不可混用：\n");
        prompt.append("  NEGATIVE_4XX → 用戶端錯誤（無效輸入、不存在資源、格式錯誤）\n");
        prompt.append("    斷言：match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus\n");
        prompt.append("  NEGATIVE_5XX → 伺服器錯誤（服務異常、第三方依賴失敗）\n");
        prompt.append("    斷言：match [500, 502, 503] contains responseStatus\n");
        prompt.append("  ❌ 禁止混合：match [400, 500] — 4xx 和 5xx 屬於不同等價類別\n\n");

        prompt.append("每個問題聚焦在：\n");
        prompt.append("  1. 邊界值（boundary）：參數的最大值、最小值、臨界點\n");
        prompt.append("  2. 無效案例（invalid）：什麼輸入 API 會拒絕（4xx）vs 伺服器錯誤（5xx）\n");
        prompt.append("  3. 業務規則（business）：API 的特殊回傳行為\n");
        prompt.append("  4. 格式規則（format）：枚舉值、字串格式\n\n");

        if (!swaggerContent.isEmpty()) {
            String snippet = swaggerContent.length() > 3000
                    ? swaggerContent.substring(0, 3000) + "\n...(截略)"
                    : swaggerContent;
            prompt.append("[Swagger 規格]\n").append(snippet).append("\n\n");
        }

        if (!odgContent.isEmpty()) {
            prompt.append("[ODG 操作描述]\n").append(odgContent).append("\n\n");
        }

        if (!karateContent.isEmpty()) {
            String snippet = karateContent.length() > 2000
                    ? karateContent.substring(0, 2000) + "\n...(截略)"
                    : karateContent;
            prompt.append("[目前 Karate 腳本（Stage 1 修正後）]\n").append(snippet).append("\n\n");
        }

        prompt.append("[輸出格式] 每個問題一行，格式嚴格如下（| 分隔）：\n");
        prompt.append("Q1|boundary|問題文字|提示文字|OPT:選項值:選項說明:EP類型,...\n");
        prompt.append("EP 類型只能是：POSITIVE / NEGATIVE_4XX / NEGATIVE_5XX\n");
        prompt.append("OPT 欄可留空，但 | 要保留\n\n");
        prompt.append("[範例輸出]\n");
        prompt.append("Q1|boundary|/{resourceId} 的路徑參數是否有長度或格式限制？|確認邊界值|OPT:validValue:合法值（如典型正常輸入）:POSITIVE,OPT:tooLong:超長字串（50字元以上）:NEGATIVE_4XX\n");
        prompt.append("Q2|invalid|傳入不存在的資源 ID 時 API 回傳什麼狀態碼？|查看錯誤狀態碼|OPT:notFound404:不存在回傳 404:NEGATIVE_4XX,OPT:badFormat400:格式錯誤回傳 400:NEGATIVE_4XX,OPT:serverError500:伺服器異常:NEGATIVE_5XX\n");
        prompt.append("Q3|business|查詢結果為空時 API 回傳 204 還是 200？|確認空資料行為|OPT:always200:永遠回傳 200 含空物件:POSITIVE,OPT:empty204:空時回傳 204:POSITIVE\n");

        try {
            ChatResponse response = chatModel.call(new Prompt(prompt.toString()));
            String raw = response.getResult().getOutput().getText().trim();
            System.out.println("  [GPT] 問題生成原始回應：\n" + raw);
            return parseQuestions(raw);
        } catch (Exception e) {
            System.err.println("  [InteractiveValidator] 問題生成失敗: " + e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * 解析 LLM 回傳的問題格式：
     *   Q1|topic|text|hint|OPT:val:label:EP_TYPE,...
     */
    private List<Question> parseQuestions(String raw) {
        List<Question> questions = new ArrayList<>();
        for (String line : raw.split("\n")) {
            line = line.trim();
            if (line.isEmpty() || !line.startsWith("Q")) continue;
            String[] parts = line.split("\\|", 5);
            if (parts.length < 3) continue;

            String id    = parts[0].trim();
            String topic = parts[1].trim();
            String text  = parts[2].trim();
            String hint  = parts.length >= 4 ? parts[3].trim() : "";

            // 解析 OPT 選項
            // 支援兩種 LLM 格式：
            //   標準格式：OPT:val:label text:EP_TYPE
            //   Arrow 格式：OPT:val:label text → EP_TYPE   (LLM 有時省略尾部冒號)
            List<QuestionOption> options = new ArrayList<>();
            if (parts.length >= 5 && !parts[4].trim().isEmpty()) {
                // 先以逗號切分，但逗號可能在 OPT label 內，所以用前綴重新拼接
                // 用 (?=OPT:) 為分隔點（lookahead，只拆在 OPT: 前面的逗號）
                String optRaw = parts[4].trim();
                String[] optTokens = optRaw.split(",(?=OPT:)");
                for (String optStr : optTokens) {
                    optStr = optStr.trim();
                    if (!optStr.startsWith("OPT:")) continue;
                    String inner = optStr.substring(4); // 去掉 "OPT:"
                    String[] optParts = inner.split(":", 3);

                    String value, label, epTypeStr;
                    if (optParts.length >= 3) {
                        // 標準格式：val:label:EP_TYPE
                        value     = optParts[0].trim();
                        label     = optParts[1].trim();
                        epTypeStr = optParts[2].trim();
                    } else if (optParts.length == 2) {
                        // Arrow 格式：val:label → EP_TYPE
                        value = optParts[0].trim();
                        String labelAndEp = optParts[1].trim();
                        // 嘗試從 label 尾部提取 → EP_TYPE
                        java.util.regex.Matcher arrowM = java.util.regex.Pattern
                                .compile("→\\s*(POSITIVE|NEGATIVE_4XX|NEGATIVE_5XX)\\s*$")
                                .matcher(labelAndEp);
                        if (arrowM.find()) {
                            epTypeStr = arrowM.group(1);
                            label = labelAndEp.substring(0, arrowM.start()).trim();
                        } else {
                            continue; // 無法解析，跳過
                        }
                    } else {
                        continue;
                    }

                    try {
                        EpType epType = EpType.valueOf(epTypeStr.trim());
                        options.add(new QuestionOption(value, label, epType));
                    } catch (IllegalArgumentException ignored) {}
                }
            }

            if (!text.isEmpty()) {
                questions.add(new Question(id, topic, text, hint, true, options));
            }
        }
        System.out.println("  [GPT] 成功解析 " + questions.size() + " 個問題");
        return questions;
    }

    // ────────────────────────────────────────────────────────────────────────
    // 等待回答
    // ────────────────────────────────────────────────────────────────────────

    private boolean waitForAnswers(InteractiveSession session, int timeoutSec) {
        long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
        int  elapsed  = 0;

        while (System.currentTimeMillis() < deadline) {
            if (session.isCompleted()) {
                System.out.println("  [Wait] 使用者已回答完畢（已等 " + elapsed + " 秒）");
                return true;
            }
            try {
                Thread.sleep(2000);
                elapsed += 2;
                // 只在未完成時才印等待訊息
                if (elapsed % 30 == 0 && !session.isCompleted()) {
                    System.out.println("  [Wait] 繼續等待使用者回答... 已等 " + elapsed + " 秒");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return session.isCompleted();
    }

    private void fillDefaultAnswers(InteractiveSession session) {
        for (Question q : session.questions) {
            if (!session.answers.containsKey(q.id)) {
                session.answers.put(q.id, "[使用者未回答，依 Swagger 規格預設]");
            }
        }
        session.completed = true;
    }

    // ────────────────────────────────────────────────────────────────────────
    // 組合 enrichedPrompt（v2.0：4xx/5xx 分離）
    // ────────────────────────────────────────────────────────────────────────

    /**
     * v3.2：把使用者回答翻譯成「具體測試生成指令」送給再生成 LLM。
     *
     * 舊版問題：只把 answerText 原文送出（如 "range2023to2025"），
     *           LLM 不知道這代表「正向 Examples 用 2023/2024/2025，負向用 99999」。
     *
     * 新版改進：
     *   1. 選項的 label 裡包含具體測試值 → 直接出現在 enrichedPrompt
     *   2. EP 類型明確對應斷言 → LLM 不需要推斷
     *   3. path_confirm 類問題的回答 → 生成「禁止測試的 endpoint 清單」
     *   4. query_param 類問題的回答 → 生成「query param 合法/非法值列表」
     *
     * 傳回給 LLM 的型態：String（純文字），透過 new Prompt(enrichedPrompt) 傳入。
     */
    public String buildEnrichedPrompt(String swaggerContent, String odgContent,
                                      Map<String, String> answers) {
        return buildEnrichedPromptWithOptions(swaggerContent, odgContent,
                answers, Collections.emptyMap(), Collections.emptyMap());
    }

    /**
     * 完整版本（含選項物件和問題 topic 對應），由 runGlobalQaSession 呼叫。
     */
    public String buildEnrichedPromptWithOptions(String swaggerContent, String odgContent,
                                                 Map<String, String> answers,
                                                 Map<String, QuestionOption> selectedOptions,
                                                 Map<String, String> questionTopics) {
        StringBuilder sb = new StringBuilder();

        sb.append("【使用者確認的等價劃分規則 — 優先於 Swagger 推論，LLM 必須嚴格遵守】\n\n");

        // ── 區塊 0：硬性規則（不受使用者回答影響，永遠套用）─────────────────
        // 這些規則是 Karate 測試生成的基礎，任何使用者回答都不能覆蓋它們
        sb.append("╔══════════════════════════════════════════════════════════════════╗\n");
        sb.append("║  ★ 硬性規則（最高優先，任何情況下都不可違反）                  ║\n");
        sb.append("╚══════════════════════════════════════════════════════════════════╝\n\n");

        sb.append("硬性規則 1 — 「資源不存在」永遠是 NEGATIVE_4XX（404），不是 5xx：\n");
        sb.append("  ❌ 禁止：把「不存在的資源 ID」等「資源不存在」的 Scenario 斷言寫成 match [500, 502, 503]\n");
        sb.append("  ✅ 正確：match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus\n");
        sb.append("  理由：HTTP 404 Not Found 是 4xx 用戶端錯誤，不是伺服器崩潰（5xx）\n\n");

        sb.append("硬性規則 2 — 「無效格式值」和「超出範圍值」只能放進負向 Examples，不能放正向：\n");
        sb.append("  ❌ 禁止：在正向 Scenario Outline 的 Examples 裡放 year=10000、year=abcde、\n");
        sb.append("           year=1899、country=XX 等明顯無效的值\n");
        sb.append("  ✅ 正確：正向 Examples 只放 API 能正常處理的合法值（如 2023、2024、US、DE）\n");
        sb.append("  ✅ 正確：無效值只出現在「4xx 負向 Scenario Outline」的 Examples\n");
        sb.append("  理由：混入無效值的正向 Scenario 會得到 400/404/500，永遠不通過\n\n");

        sb.append("硬性規則 3 — 5xx Scenario 只在以下情況生成：\n");
        sb.append("  ✅ 使用者明確說「這個 API 可能因為伺服器問題（DB 斷線、OOM）回 500」\n");
        sb.append("  ❌ 禁止：因為「輸入不合法」就生成 5xx Scenario\n");
        sb.append("  ❌ 禁止：不確定時就生成 5xx Scenario（預設不生成）\n\n");

        sb.append("硬性規則 4 — 斷言清單的三個等價類別絕對不可混合：\n");
        sb.append("  POSITIVE     → Then match [200, 201, 202, 204] contains responseStatus\n");
        sb.append("  NEGATIVE_4XX → Then match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus\n");
        sb.append("  NEGATIVE_5XX → Then match [500, 502, 503] contains responseStatus\n");
        sb.append("  ❌ 禁止 match [400, 500]、match [200, 404]、match [400, 401, 500] 等混合清單\n\n");

        // ── 區塊 1：把每個回答翻譯成具體的測試生成指令 ──────────────────────
        if (!answers.isEmpty()) {
            sb.append("═══ 使用者回答 → 具體測試生成指令 ═══\n\n");

            for (Map.Entry<String, String> entry : answers.entrySet()) {
                String qId  = entry.getKey();
                String ans  = entry.getValue();
                if (ans == null || ans.trim().isEmpty() || ans.contains("[使用者未回答")) continue;

                QuestionOption opt    = selectedOptions.get(qId);
                String topic          = questionTopics.getOrDefault(qId, "");

                sb.append("── ").append(qId).append(" ──\n");

                // 嘗試從括號格式提取所有選項 value（多選情況）
                java.util.regex.Matcher bracketM = java.util.regex.Pattern
                        .compile("\\[選項:([^\\]]+)\\]").matcher(ans);
                List<String> selectedValues = new ArrayList<>();
                if (bracketM.find()) {
                    selectedValues = Arrays.asList(bracketM.group(1).trim().split(",\\s*"));
                }

                // 同時提取 EP 類別（括號格式）
                java.util.regex.Matcher epBracketM = java.util.regex.Pattern
                        .compile("\\[EP類別:([^\\]]+)\\]").matcher(ans);
                String bracketEpType = epBracketM.find() ? epBracketM.group(1).trim() : null;

                if (opt != null) {
                    // 有明確匹配的選項物件
                    sb.append("  使用者選擇：").append(opt.label).append("\n");
                    sb.append("  EP 類型：").append(opt.epType.name()).append("\n");
                    sb.append("  Karate 斷言：Then ").append(epTypeToAssertion(opt.epType)).append("\n");
                    sb.append(buildTopicSpecificInstruction(topic, opt, ans));
                } else if (bracketEpType != null) {
                    // 括號格式但 selectedOptions 沒有對應 QuestionOption（例如選了多個 value）
                    sb.append("  使用者 EP 類別：").append(bracketEpType).append("\n");
                    if (!selectedValues.isEmpty())
                        sb.append("  選擇的選項值：").append(String.join(", ", selectedValues)).append("\n");
                    // 依 EP 類別決定斷言
                    try {
                        EpType ep = EpType.valueOf(bracketEpType);
                        sb.append("  Karate 斷言：Then ").append(epTypeToAssertion(ep)).append("\n");
                        sb.append("  → 識別為 ").append(ep.name())
                                .append(" 情境，斷言使用：").append(epTypeToAssertion(ep)).append("\n");
                    } catch (IllegalArgumentException ignored) {
                        sb.append("  → 請依此說明決定 EP 類型和斷言方向\n");
                    }

                } else {
                    // 純自由輸入（無括號格式，無匹配選項）
                    sb.append("  使用者說明：").append(ans).append("\n");
                    sb.append("  ").append(buildFreeTextInstruction(topic, ans)).append("\n");
                }
                sb.append("\n");
            }
        }

        // ── 區塊 2：強制斷言規則（再次重申）───────────────────────────────────
        sb.append("═══ 斷言規則（強制，不可混合）═══\n\n");
        sb.append("POSITIVE     → Then ").append(STATUS_POSITIVE).append("\n");
        sb.append("NEGATIVE_4XX → Then ").append(STATUS_NEG_4XX).append("\n");
        sb.append("NEGATIVE_5XX → Then ").append(STATUS_NEG_5XX).append("\n");
        sb.append("❌ 4xx 和 5xx 必須在不同 Scenario，不可出現在同一個 match 清單\n");
        sb.append("❌ 正向和負向必須在不同 Scenario\n\n");

        // ── 區塊 3：4xx / 5xx 使用情境 ──────────────────────────────────────
        sb.append("4xx 適用情境（用戶端輸入錯誤，以下情況一律用 NEGATIVE_4XX）：\n");
        sb.append("  • 資源不存在（404 Not Found）← 最常見的誤判！這是 4xx 不是 5xx\n");
        sb.append("  • 參數格式錯誤（字串傳給整數型參數、特殊字元等）\n");
        sb.append("  • 參數值超出合法範圍（超過 min/max）\n");
        sb.append("  • 必填參數缺失\n\n");
        sb.append("5xx 適用情境（伺服器基礎設施問題，不因使用者輸入而觸發）：\n");
        sb.append("  • 資料庫連線中斷\n");
        sb.append("  • 第三方服務崩潰\n");
        sb.append("  • 記憶體不足（OOM）\n");
        sb.append("  • 預設：不生成 5xx Scenario，除非使用者明確確認\n\n");

        // ── 區塊 4：固定路徑 endpoint 規則 + 強制 Examples 數量規定 ───────────
        sb.append("╔══════════════════════════════════════════════════════════════════╗\n");
        sb.append("║  ★ Scenario 生成規則（必須遵守 Examples 最低數量）              ║\n");
        sb.append("╚══════════════════════════════════════════════════════════════════╝\n\n");

        sb.append("結構規則：\n");
        sb.append("  固定路徑（無 path param）→ 只生成正向 Scenario，禁止負向。\n");
        sb.append("  有 path param → 生成正向 Outline + 4xx 負向 Outline（5xx 僅在確認後生成）。\n");
        sb.append("  每條 path 最多一個正向、一個 4xx 負向、一個 5xx 負向 Scenario，禁止重複。\n\n");

        sb.append("╔══════════════════════════════════════════════════════════════════╗\n");
        sb.append("║  ★ 強制 Examples 最低數量（最重要，違反即重新生成）             ║\n");
        sb.append("╚══════════════════════════════════════════════════════════════════╝\n\n");

        sb.append("每個端點的每種 Scenario Outline 的 Examples 數量強制要求：\n\n");

        sb.append("【正向 Scenario（POSITIVE / 2xx）】\n");
        sb.append("  ✅ 最少 10 筆 Examples（強制），最多不限\n");
        sb.append("  正向 Examples 必須覆蓋以下類別（每類至少 1~2 筆）：\n");
        sb.append("    ① 最典型的正常輸入（API 最常見用途）\n");
        sb.append("    ② 邊界值下界（最小合法值）\n");
        sb.append("    ③ 邊界值上界（最大合法值）\n");
        sb.append("    ④ 大小寫變體（如果參數是字串且 API 不區分大小寫）\n");
        sb.append("    ⑤ 不同有效資料樣本（例如不同國家碼、不同 ID、不同年份）\n");
        sb.append("    ⑥ 中間值（非邊界的普通合法值）\n");
        sb.append("    ⑦ 特殊合法格式（如帶連字號、帶底線的合法字串）\n");
        sb.append("  ❌ 禁止正向 Examples 少於 10 筆\n");
        sb.append("  ❌ 禁止在正向 Examples 放任何無效值（格式錯誤 / 超出範圍 / 不存在資源）\n\n");

        sb.append("【4xx 負向 Scenario（NEGATIVE_4XX）】\n");
        sb.append("  ✅ 最少 5 筆 Examples（強制），最多不限\n");
        sb.append("  4xx 負向 Examples 必須覆蓋以下類別（每類至少 1 筆）：\n");
        sb.append("    ① 不存在的資源識別碼（→ 404）\n");
        sb.append("    ② 格式完全錯誤的值（如數字參數傳字串，→ 400/422）\n");
        sb.append("    ③ 超出範圍的值（太大 / 太小，→ 400/422）\n");
        sb.append("    ④ 特殊字元或空白混入（如 !, @, #, space，→ 400）\n");
        sb.append("    ⑤ 空字串以外的非法字串（如 null 字面值、純數字當字串等）\n");
        sb.append("  ❌ 禁止 4xx 負向 Examples 少於 5 筆\n");
        sb.append("  ❌ 禁止在 4xx 負向 Examples 放任何合法的正常值\n\n");

        sb.append("【5xx 負向 Scenario（NEGATIVE_5XX）】\n");
        sb.append("  僅在使用者明確確認有 5xx 情境時生成。\n");
        sb.append("  若生成，最少 3 筆 Examples，代表不同的觸發伺服器錯誤的輸入場景。\n\n");

        sb.append("【固定路徑（無 path param）的端點】\n");
        sb.append("  只生成一個不帶 Examples 的 Scenario（非 Outline），測試一次即可。\n\n");

        sb.append("╔══════════════════════════════════════════════════════════════════╗\n");
        sb.append("║  補強後 Swagger 的端點：不得因 Swagger 原本缺少資訊而減少數量  ║\n");
        sb.append("╚══════════════════════════════════════════════════════════════════╝\n\n");
        sb.append("  → Swagger 補強已完成，資訊已補充完整\n");
        sb.append("  → 即使原始 Swagger 缺少 4xx response 定義 / parameter description / example，\n");
        sb.append("     仍必須生成足量 Examples（正向 ≥10 筆，4xx 負向 ≥5 筆）\n");
        sb.append("  → 使用合理推論填補缺失資訊，不以「Swagger 不完整」為由減少 Scenario\n\n");

        sb.append("如果使用者未回答某個問題，依 Swagger 規格的 minimum / maximum / enum 推論，\n");
        sb.append("仍須達到上述最低 Examples 數量要求。\n\n");

        return sb.toString();
    }

    /**
     * 根據問題 topic 和使用者選擇的選項，生成具體的測試值指令。
     * 泛化設計：topic 由 LLM 在生成問題時設定，這裡對應到具體指令。
     */
    private String buildTopicSpecificInstruction(String topic, QuestionOption opt, String answerText) {
        StringBuilder inst = new StringBuilder();
        String label = opt.label; // 包含具體測試值的說明文字

        switch (topic.toLowerCase()) {
            case "path_confirm":
                if (answerText.toLowerCase().contains("wrong") ||
                        answerText.toLowerCase().contains("remove") ||
                        answerText.toLowerCase().contains("incorrect")) {
                    inst.append("  ⚠️  部分 endpoint 路徑不正確，請移除或修正下列路徑後再生成：\n");
                    inst.append("      使用者說明：").append(label).append("\n");
                    inst.append("  指令：只測試使用者確認正確的 endpoint，移除錯誤路徑的 Scenario。\n");
                } else {
                    inst.append("  ✅ 所有 endpoint 路徑已確認正確，可以全部測試。\n");
                }
                break;

            case "boundary":
                inst.append("  指令：").append(label).append("\n");
                if (opt.epType == EpType.POSITIVE) {
                    inst.append("  → 正向 Examples 值從此範圍內選取\n");
                    inst.append("  → 不要使用此範圍以外的值作為正向 Examples\n");
                } else if (opt.epType == EpType.NEGATIVE_4XX) {
                    inst.append("  → 4xx 負向 Examples 使用超出此範圍的值\n");
                }
                break;

            case "query_param":
                inst.append("  指令：").append(label).append("\n");
                if (opt.epType == EpType.POSITIVE) {
                    inst.append("  → query param 只使用合法值（不傳 0 或負數）\n");
                } else if (opt.epType == EpType.NEGATIVE_4XX) {
                    inst.append("  → query param 傳入非法值（0、負數、或超出範圍）時預期 4xx\n");
                    inst.append("  → 如果 query param 是可選的，不傳該 param 視為正向（API 有預設值）\n");
                }
                break;

            case "invalid":
                inst.append("  指令：").append(label).append("\n");
                if (opt.epType == EpType.NEGATIVE_5XX) {
                    // 純 HTTP 語義判斷：只看 option.value 和 label 有沒有 4xx 相關的
                    // HTTP 標準詞彙，不依賴任何 API 特定業務詞彙（country / breed 等）
                    boolean isClientError = isClientErrorMisclassifiedAs5xx(opt.value, label);
                    if (isClientError) {
                        inst.append("  ⚠️  自動修正：此情境屬於用戶端錯誤（HTTP 4xx），不是伺服器錯誤（5xx）。\n");
                        inst.append("  → 已覆蓋為 NEGATIVE_4XX\n");
                        inst.append("  → 斷言使用：").append(STATUS_NEG_4XX).append("\n");
                        inst.append("  → 不生成 5xx Scenario 用於此情境\n");
                    } else {
                        inst.append("  → 無效輸入觸發伺服器錯誤，預期 5xx\n");
                        inst.append("  → 使用 5xx 全集斷言：").append(STATUS_NEG_5XX).append("\n");
                        inst.append("  → 加上 # API_BUG 注解（無效輸入回 5xx 是 API 異常行為）\n");
                    }
                } else if (opt.epType == EpType.NEGATIVE_4XX) {
                    inst.append("  → 無效輸入預期 4xx（包含 404 Not Found）\n");
                    inst.append("  → 使用 4xx 全集斷言：").append(STATUS_NEG_4XX).append("\n");
                    inst.append("  → 不生成 5xx Scenario 用於此類無效輸入\n");
                }
                break;

            case "server":
                if (opt.epType == EpType.NEGATIVE_5XX) {
                    inst.append("  → 生成 5xx 負向 Scenario，斷言：").append(STATUS_NEG_5XX).append("\n");
                    inst.append("  指令：").append(label).append("\n");
                } else {
                    inst.append("  → 不生成 5xx Scenario（使用者確認不預期伺服器錯誤）\n");
                }
                break;

            default:
                // 未知 topic：把 label 直接送出
                inst.append("  指令：").append(label).append("\n");
                inst.append("  → 依 EP 類型 ").append(opt.epType.name())
                        .append(" 生成對應 Scenario\n");
        }
        return inst.toString();
    }

    /**
     * 純 HTTP 語義判斷：這個被標記為 NEGATIVE_5XX 的選項，
     * 實際上是用戶端錯誤（4xx）嗎？
     *
     * 泛化設計原則：
     *   - 只使用 HTTP 標準詞彙，完全不依賴任何 API 特定業務詞彙
     *   - 判斷依據有兩個維度：
     *       維度 1：option.value 含 HTTP 4xx 狀態碼數字（404、400、401、403 等）
     *       維度 2：label 含 HTTP RFC 標準描述詞彙（not found、bad request、unauthorized 等）
     *   - 兩個維度任一成立 → 判定為用戶端錯誤（應為 NEGATIVE_4XX）
     *
     * 移除的東西（之前的版本）：
     *   - "invalid country"、"invalid breed" 等業務詞彙 → 不泛化，已刪除
     *   - "invalid resource"、"invalid code" 等半泛化詞彙 → 太模糊，已刪除
     *
     * 保留的東西：
     *   - HTTP 狀態碼數字（40x 系列）
     *   - HTTP RFC 標準用語（Not Found、Bad Request、Unauthorized 等）
     *   - 通用的「資源不存在」表達方式（doesn't exist / does not exist / nonexistent）
     */
    private boolean isClientErrorMisclassifiedAs5xx(String optionValue, String label) {
        // 維度 1：option.value 直接包含 4xx 狀態碼數字
        // （LLM 生成問題時常把 "notFound404" 或 "error404" 作為 value）
        String lowerValue = optionValue != null ? optionValue.toLowerCase() : "";
        boolean valueHas4xx = lowerValue.contains("404")
                || lowerValue.contains("400")
                || lowerValue.contains("401")
                || lowerValue.contains("403")
                || lowerValue.contains("405")
                || lowerValue.contains("422")
                || lowerValue.contains("429");

        // 維度 2：label 包含 HTTP RFC 標準描述詞彙（與 API 業務無關）
        String lowerLabel = label != null ? label.toLowerCase() : "";
        boolean labelDescribes4xx =
                // HTTP 404 的標準描述
                lowerLabel.contains("not found")
                        || lowerLabel.contains("404")
                        // HTTP 400 的標準描述
                        || lowerLabel.contains("bad request")
                        || lowerLabel.contains("400")
                        // HTTP 401/403 的標準描述
                        || lowerLabel.contains("unauthorized")
                        || lowerLabel.contains("forbidden")
                        // 資源不存在的通用表達（不含業務詞彙）
                        || lowerLabel.contains("nonexistent")
                        || lowerLabel.contains("doesn't exist")
                        || lowerLabel.contains("does not exist")
                        || lowerLabel.contains("non-existent")
                        // 格式/驗證錯誤的通用表達
                        || lowerLabel.contains("validation error")
                        || lowerLabel.contains("invalid format")
                        || lowerLabel.contains("wrong format")
                        || lowerLabel.contains("unprocessable");

        return valueHas4xx || labelDescribes4xx;
    }

    /** 自由輸入（非選項）的文字指令翻譯 */
    private String buildFreeTextInstruction(String topic, String text) {
        // 嘗試從自由文字中識別 EP 類型相關關鍵字
        String lower = text.toLowerCase();
        boolean mentions4xx = lower.contains("404") || lower.contains("400")
                || lower.contains("4xx") || lower.contains("not found")
                || lower.contains("invalid") || lower.contains("client error");
        boolean mentions5xx = lower.contains("500") || lower.contains("5xx")
                || lower.contains("server error") || lower.contains("crash");

        StringBuilder inst = new StringBuilder();
        inst.append("使用者指定：「").append(text).append("」\n");
        if (mentions5xx && !mentions4xx) {
            inst.append("  → 識別為 5xx 負向情境，斷言使用：").append(STATUS_NEG_5XX);
        } else if (mentions4xx) {
            inst.append("  → 識別為 4xx 負向情境，斷言使用：").append(STATUS_NEG_4XX);
        } else {
            inst.append("  → 請依此說明決定 EP 類型和斷言方向");
        }
        return inst.toString();
    }

    /** 將 EpType 對應到 Karate 斷言字串 */
    private static String epTypeToAssertion(EpType epType) {
        switch (epType) {
            case POSITIVE:     return STATUS_POSITIVE;
            case NEGATIVE_4XX: return STATUS_NEG_4XX;
            case NEGATIVE_5XX: return STATUS_NEG_5XX;
            default:           return "(unknown)";
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    // 工具方法
    // ────────────────────────────────────────────────────────────────────────

    private String extractSwaggerContent(List<FileData> fileDataList) {
        for (FileData file : fileDataList) {
            String c = file.getContent().trim();
            if (c.startsWith("{") && (c.contains("\"openapi\"") || c.contains("\"swagger\"") || c.contains("\"paths\"")))
                return c;
            if (c.startsWith("openapi:") || c.startsWith("swagger:") || c.contains("\npaths:"))
                return c;
        }
        for (FileData file : fileDataList) {
            String fn = file.getFileName().toLowerCase();
            if (fn.contains("swagger") || fn.contains("openapi") || fn.endsWith(".yaml") || fn.endsWith(".yml"))
                return file.getContent();
        }
        return "";
    }

    private String extractOdgContent(List<FileData> fileDataList) {
        for (FileData file : fileDataList) {
            String fn = file.getFileName().toLowerCase();
            if (fn.contains("odg") || (fn.endsWith(".json") && file.getContent().contains("\"operations\"")))
                return file.getContent();
        }
        int jsonCount = 0;
        for (FileData file : fileDataList) {
            if (file.getFileName().toLowerCase().endsWith(".json")) {
                jsonCount++;
                if (jsonCount == 2) return file.getContent();
            }
        }
        return "";
    }
}