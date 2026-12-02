package Karate;

import Prompts.PromptLibrary;
import FileChooser.MultiFileChooser.FileData;
import Karate.tools.ParamRowValidator;
import Karate.tools.StatusSets;
import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;
import Karate.tools.SwaggerSpec;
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
 *   NEGATIVE_4XX → match [400, 401, 403, 404, 405, 406, 409, 410, 413, 414, 415, 422, 429, 431] contains responseStatus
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
    public static final String STATUS_POSITIVE  = StatusSets.POSITIVE_MATCH;
    /** 4xx 負向測試（用戶端錯誤） */
    public static final String STATUS_NEG_4XX   = StatusSets.NEG_4XX_MATCH;
    /** 5xx 負向測試（伺服器錯誤） */
    public static final String STATUS_NEG_5XX   = StatusSets.NEG_5XX_MATCH;
    /** 4xx + 5xx 混合（禁用！僅用於訊息提示） */
    public static final String STATUS_NEG_MIXED_FORBIDDEN =
            "match [400, 401, 403, 404, 405, 409, 422, 429, 500, 502, 503] contains responseStatus";

    /**
     * 問答結果的標記：enrichedPrompt 固定含有 5xx 等說明文字，程式不能靠關鍵字判斷，要看這兩個標記。
     * 使用者真的回答過才有 ANSWERED；真的確認有 5xx 情境才有 CONFIRMED_5XX。
     */
    public static final String MARKER_USER_ANSWERED      = "[USER_ANSWERED]";
    public static final String MARKER_USER_CONFIRMED_5XX = "[USER_CONFIRMED_5XX]";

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
        /** API endpoint（如 /resources/{id}/images） */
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
        /** 顯示用 key，例如 "GET /resources/{id}/images" */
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
        /** Scenario 名稱後綴建議（LLM 給出，如 "valid resource names"） */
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
        /** 多選時每個選到的選項（selectedOptions 只有第一個）。 */
        public final Map<String, List<QuestionOption>> allSelectedOptions;
        public volatile boolean completed;

        public InteractiveSession(String sessionId, List<Question> questions) {
            this.sessionId       = sessionId;
            this.questions       = Collections.unmodifiableList(new ArrayList<>(questions));
            this.answers         = Collections.synchronizedMap(new LinkedHashMap<>());
            this.epRules         = Collections.synchronizedList(new ArrayList<>());
            this.selectedOptions = Collections.synchronizedMap(new LinkedHashMap<>());
            this.allSelectedOptions = Collections.synchronizedMap(new LinkedHashMap<>());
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

                        // ── 比對 QuestionOption，全部保留（前端可以多選）──────────
                        List<QuestionOption> matched = new ArrayList<>();
                        for (QuestionOption opt : q.options) {
                            if (submitted.stream().anyMatch(v -> v.trim().equalsIgnoreCase(opt.value)))
                                matched.add(opt);
                        }
                        if (!matched.isEmpty()) {
                            selectedOptions.put(questionId, matched.get(0));
                            allSelectedOptions.put(questionId, matched);
                        }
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
                session.answers, session.allSelectedOptions, questionTopics);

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
     *             ③ 不驗證 endpoint 路徑存在 → LLM 捏造 Resource（單數）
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
        prompt.append(PromptLibrary.render("interactive/global_questions", "part01", "targetCount", targetCount));
        if (ctx.endpointLines.isEmpty()) {
            prompt.append(PromptLibrary.get("interactive/global_questions", "part02"));
        } else {
            ctx.endpointLines.forEach(ep -> prompt.append(PromptLibrary.render("interactive/global_questions", "part03", "ep", ep)));
        }

        if (!ctx.integerParamsWithoutBounds.isEmpty()) {
            prompt.append(PromptLibrary.get("interactive/global_questions", "part04"));
            ctx.integerParamsWithoutBounds.forEach(p ->
                    prompt.append(PromptLibrary.render("interactive/global_questions", "part05", "p", p)));
        }

        if (!ctx.queryParams.isEmpty()) {
            prompt.append(PromptLibrary.get("interactive/global_questions", "part06"));
            ctx.queryParams.forEach(p -> prompt.append(PromptLibrary.render("interactive/global_questions", "part07", "p", p)));
        }

        if (!ctx.enumParams.isEmpty()) {
            prompt.append(PromptLibrary.get("interactive/global_questions", "part08"));
            ctx.enumParams.forEach(p -> prompt.append(PromptLibrary.render("interactive/global_questions", "part09", "p", p)));
        }

        if (!ctx.stringPathParams.isEmpty()) {
            prompt.append(PromptLibrary.get("interactive/global_questions", "part10"));
            ctx.stringPathParams.forEach(p -> prompt.append(PromptLibrary.render("interactive/global_questions", "part11", "p", p)));
        }

        // ── Step 3：告訴 LLM 每種情況要問什麼 ─────────────────────────────────
        prompt.append(PromptLibrary.get("interactive/global_questions", "part12"));
        if (!ctx.integerParamsWithoutBounds.isEmpty()) {
            // 從 ctx 取第一個實際參數名稱當範例，不寫死 "number"
            String exampleParam = ctx.integerParamsWithoutBounds.get(0)
                    .replaceAll("\\s.*", "").trim(); // 只取參數名稱部分
            prompt.append(PromptLibrary.render("interactive/global_questions", "part13", "exampleParam", exampleParam));
        } else {
            prompt.append(PromptLibrary.get("interactive/global_questions", "part14"));
        }

        prompt.append(PromptLibrary.get("interactive/global_questions", "part15"));

        // ── 原始 Swagger 截略（讓 LLM 可以查閱細節）──────────────────────────
        if (!swaggerContent.isEmpty()) {
            String snip = swaggerContent.length() > 3500
                    ? swaggerContent.substring(0, 3500) + "\n...(truncated)" : swaggerContent;
            prompt.append(PromptLibrary.render("interactive/global_questions", "part16", "snip", snip));
        }
        if (!karateContent.isEmpty()) {
            String snip = karateContent.length() > 1200
                    ? karateContent.substring(0, 1200) + "\n...(truncated)" : karateContent;
            prompt.append(PromptLibrary.render("interactive/global_questions", "part17", "snip", snip));
        }

        // ── 輸出格式 ────────────────────────────────────────────────────────────
        prompt.append(PromptLibrary.render("interactive/global_questions", "part18", "targetCount", targetCount));
        if (!ctx.integerParamsWithoutBounds.isEmpty())
            prompt.append(PromptLibrary.render("interactive/global_questions", "part19", "value1", String.join(", ", ctx.integerParamsWithoutBounds)));
        if (!ctx.queryParams.isEmpty())
            prompt.append(PromptLibrary.render("interactive/global_questions", "part20", "value1", String.join(", ", ctx.queryParams)));
        if (!ctx.stringPathParams.isEmpty())
            prompt.append(PromptLibrary.render("interactive/global_questions", "part21", "value1", String.join(", ", ctx.stringPathParams)));
        prompt.append(PromptLibrary.render("interactive/global_questions", "part22", "targetCount", targetCount));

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

        for (SwaggerSpec.Endpoint ep : SwaggerSpec.parse(swagger).endpoints()) {
            ctx.endpointLines.add(ep.key);
            for (ParamConstraint p : ParamRowValidator.rowParams(ep)) addParamToContext(ep.path, p, ctx);
        }

        System.out.println("[CTX] Extracted API context for question generation:");
        System.out.println("      endpoints=" + ctx.endpointLines.size()
                + " intNoBounds=" + ctx.integerParamsWithoutBounds.size()
                + " queryParams=" + ctx.queryParams.size()
                + " stringPathParams=" + ctx.stringPathParams.size()
                + " enumParams=" + ctx.enumParams.size());
        return ctx;
    }

    /** 同一路徑的不同方法會有相同的參數，只列一次。 */
    private void addParamToContext(String path, ParamConstraint p, ApiContextForQuestions ctx) {
        String type = p.type != null ? p.type : "string";
        String descriptor = p.name + " on " + path + " (" + type + ", " + p.in
                + (p.required ? ", required" : ", optional") + ")";
        boolean numeric = "integer".equals(type) || "number".equals(type);

        List<String> target;
        String line = descriptor;
        if (!p.enumValues.isEmpty()) {
            target = ctx.enumParams;
            line = p.name + " on " + path + " → enum: " + p.enumValues;
        } else if ("query".equals(p.in)) {
            target = ctx.queryParams;
        } else if (numeric && "path".equals(p.in)) {
            if (p.minimum != null || p.maximum != null) return;
            target = ctx.integerParamsWithoutBounds;
        } else if ("path".equals(p.in)) {
            target = ctx.stringPathParams;
        } else {
            return;
        }
        if (!target.contains(line)) target.add(line);
    }

    /**
     * 輸出格式（每組以 === 分隔）：
     *   ENDPOINT|GET|/resources/{id}/images
     *   Q1|boundary|resource 參數是否有長度限制？|確認邊界值|OPT:valid:合法值:POSITIVE,...
     *   Q2|invalid|傳入不存在的 resource 時 API 回傳什麼？||OPT:404:不存在→404:NEGATIVE_4XX,...
     *   ===
     *   ENDPOINT|GET|/resources/list
     *   Q1|business|結果為空時回傳 200 還是 204？||OPT:200:永遠200:POSITIVE,...
     *   ===
     */
    private List<EndpointQuestionGroup> generateEndpointGroupedQuestions(
            String karateContent, String swaggerContent, String odgContent,
            int maxQuestionsPerEndpoint) {

        String qCountStr = (maxQuestionsPerEndpoint <= 0) ? "2~3" : String.valueOf(maxQuestionsPerEndpoint);

        StringBuilder prompt = new StringBuilder();
        prompt.append(PromptLibrary.render("interactive/endpoint_questions", "part01", "qCountStr", qCountStr));

        // ── Swagger：先提取路徑列表（精簡摘要），再附上完整規格（截略）──────
        // 這樣即使 Swagger 很大，LLM 也能看到所有 Endpoint 名稱
        if (!swaggerContent.isEmpty()) {
            String pathsSummary = extractPathsSummary(swaggerContent);
            prompt.append(PromptLibrary.render("interactive/endpoint_questions", "part02", "pathsSummary", pathsSummary));

            // 完整 Swagger 附上，但較大時只截略不影響路徑清單
            String snip = swaggerContent.length() > 6000
                    ? swaggerContent.substring(0, 6000) + PromptLibrary.get("shared/fragments", "truncated_spec") : swaggerContent;
            prompt.append(PromptLibrary.render("interactive/endpoint_questions", "part03", "snip", snip));
        }
        if (!odgContent.isEmpty())
            prompt.append(PromptLibrary.render("interactive/endpoint_questions", "part04", "odgContent", odgContent));
        if (!karateContent.isEmpty()) {
            String snip = karateContent.length() > 1500
                    ? karateContent.substring(0, 1500) + PromptLibrary.get("shared/fragments", "truncated") : karateContent;
            prompt.append(PromptLibrary.render("interactive/endpoint_questions", "part05", "snip", snip));
        }

        prompt.append(PromptLibrary.get("interactive/endpoint_questions", "part06"));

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
                : PromptLibrary.get("shared/fragments", "no_paths");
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
     *   ENDPOINT|GET /resources/{id}/images
     *   REASONING|因為有不存在的 resource 會 404，且有長度限制會 400，5xx 不太可能
     *   GROUP|POSITIVE|value1,value2,value3|valid resource names
     *   GROUP|NEGATIVE_4XX|nonexistentvalue,,!@#$%,aaa...200字|invalid resource input
     *   ---
     */
    private List<ScenarioPlanForEndpoint> judgeScenarioPlans(
            List<EndpointQuestionGroup> groups,
            List<Map<String, String>> groupAnswers,
            String swaggerContent) {

        StringBuilder prompt = new StringBuilder();
        prompt.append(PromptLibrary.get("interactive/scenario_plans", "part01"));
        for (int i = 0; i < groups.size(); i++) {
            EndpointQuestionGroup g   = groups.get(i);
            Map<String, String> ans   = i < groupAnswers.size()
                    ? groupAnswers.get(i) : new LinkedHashMap<>();
            prompt.append(PromptLibrary.render("interactive/scenario_plans", "part02", "g_endpointKey", g.endpointKey));
            for (Question q : g.questions) {
                String a = ans.getOrDefault(q.id, PromptLibrary.get("shared/fragments", "unanswered"));
                prompt.append(PromptLibrary.render("interactive/scenario_plans", "part03", "q_topic", q.topic, "q_text", q.text, "a", a));
            }
            prompt.append(PromptLibrary.get("interactive/scenario_plans", "part04"));
        }

        if (!swaggerContent.isEmpty()) {
            String snip = swaggerContent.length() > 2000
                    ? swaggerContent.substring(0, 2000) + PromptLibrary.get("shared/fragments", "truncated") : swaggerContent;
            prompt.append(PromptLibrary.render("interactive/scenario_plans", "part05", "snip", snip));
        }

        prompt.append(PromptLibrary.get("interactive/scenario_plans", "part06"));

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
        prompt.append(PromptLibrary.get("interactive/questions", "part01"));

        if (!swaggerContent.isEmpty()) {
            String snippet = swaggerContent.length() > 3000
                    ? swaggerContent.substring(0, 3000) + PromptLibrary.get("shared/fragments", "truncated")
                    : swaggerContent;
            prompt.append(PromptLibrary.render("interactive/questions", "part02", "snippet", snippet));
        }

        if (!odgContent.isEmpty()) {
            prompt.append(PromptLibrary.render("interactive/questions", "part03", "odgContent", odgContent));
        }

        if (!karateContent.isEmpty()) {
            String snippet = karateContent.length() > 2000
                    ? karateContent.substring(0, 2000) + PromptLibrary.get("shared/fragments", "truncated")
                    : karateContent;
            prompt.append(PromptLibrary.render("interactive/questions", "part04", "snippet", snippet));
        }

        prompt.append(PromptLibrary.get("interactive/questions", "part05"));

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
            if (!line.matches("^Q\\d+\\s*\\|.*")) continue;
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
                    int firstColon = inner.indexOf(':');
                    if (firstColon < 0) continue;

                    // val:label:EP_TYPE 或 val:label → EP_TYPE。
                    // EP 類型一定在最後面，label 本身可以有冒號（例如「不存在: 回 404」）
                    String value = inner.substring(0, firstColon).trim();
                    java.util.regex.Matcher epM = java.util.regex.Pattern
                            .compile("^(.*)(?::|→)\\s*(POSITIVE|NEGATIVE_4XX|NEGATIVE_5XX)\\s*$",
                                    java.util.regex.Pattern.DOTALL)
                            .matcher(inner.substring(firstColon + 1));
                    if (!epM.matches()) continue;
                    String label = epM.group(1).trim();
                    String epTypeStr = epM.group(2);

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
                                                 Map<String, List<QuestionOption>> selectedOptions,
                                                 Map<String, String> questionTopics) {
        StringBuilder sb = new StringBuilder();
        boolean userAnswered = false;
        boolean confirmed5xx = false;

        sb.append(PromptLibrary.get("interactive/enriched_prompt", "part01"));

        // ── 區塊 1：把每個回答翻譯成具體的測試生成指令 ──────────────────────
        if (!answers.isEmpty()) {
            sb.append(PromptLibrary.get("interactive/enriched_prompt", "part02"));

            for (Map.Entry<String, String> entry : answers.entrySet()) {
                String qId  = entry.getKey();
                String ans  = entry.getValue();
                if (ans == null || ans.trim().isEmpty() || ans.contains("[使用者未回答")) continue;
                userAnswered = true;

                List<QuestionOption> opts = selectedOptions.getOrDefault(qId, Collections.emptyList());
                String topic          = questionTopics.getOrDefault(qId, "");

                sb.append(PromptLibrary.render("interactive/enriched_prompt", "part03", "qId", qId));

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

                if (!opts.isEmpty()) {
                    // 有明確匹配的選項物件（多選時每一個都要交代）
                    for (QuestionOption opt : opts) {
                        sb.append(PromptLibrary.render("interactive/enriched_prompt", "part04", "opt_label", opt.label, "value2", opt.epType.name(), "value3", epTypeToAssertion(opt.epType), "value4", buildTopicSpecificInstruction(topic, opt, ans)));
                        if (opt.epType == EpType.NEGATIVE_5XX
                                && !isClientErrorMisclassifiedAs5xx(opt.value, opt.label)) confirmed5xx = true;
                    }
                    // 使用者自己打的補充（前端把它和選項串在一起送來）
                    String extra = ans.replaceAll("\\[(EP類別|選項):[^\\]]*\\]", "").trim();
                    if (ans.contains("[") && !extra.isEmpty())
                        sb.append(PromptLibrary.render("interactive/enriched_prompt", "part05", "extra", extra));
                } else if (bracketEpType != null) {
                    if (bracketEpType.contains(EpType.NEGATIVE_5XX.name())) confirmed5xx = true;
                    // 括號格式但 selectedOptions 沒有對應 QuestionOption（例如選了多個 value）
                    sb.append(PromptLibrary.render("interactive/enriched_prompt", "part06", "bracketEpType", bracketEpType));
                    if (!selectedValues.isEmpty())
                        sb.append(PromptLibrary.render("interactive/enriched_prompt", "part07", "value1", String.join(", ", selectedValues)));
                    // 依 EP 類別決定斷言
                    try {
                        EpType ep = EpType.valueOf(bracketEpType);
                        sb.append(PromptLibrary.render("interactive/enriched_prompt", "part08", "value1", epTypeToAssertion(ep), "value2", ep.name()));
                    } catch (IllegalArgumentException ignored) {
                        sb.append(PromptLibrary.get("interactive/enriched_prompt", "part09"));
                    }

                } else {
                    // 純自由輸入（無括號格式，無匹配選項）
                    sb.append(PromptLibrary.render("interactive/enriched_prompt", "part10", "ans", ans, "value2", buildFreeTextInstruction(topic, ans)));
                    if (freeTextMeans5xx(ans)) confirmed5xx = true;
                }
                sb.append(PromptLibrary.get("interactive/enriched_prompt", "part11"));
            }
        }

        if (userAnswered) sb.append(PromptLibrary.render("interactive/enriched_prompt", "part12", "MARKER_USER_ANSWERED", MARKER_USER_ANSWERED));
        if (confirmed5xx) sb.append(PromptLibrary.render("interactive/enriched_prompt", "part13", "MARKER_USER_CONFIRMED_5XX", MARKER_USER_CONFIRMED_5XX));
        if (userAnswered) sb.append(PromptLibrary.get("interactive/enriched_prompt", "part14"));

        // ── 區塊 2：強制斷言規則（再次重申）───────────────────────────────────
        sb.append(PromptLibrary.render("interactive/enriched_prompt", "part15", "STATUS_POSITIVE", STATUS_POSITIVE, "STATUS_NEG_4XX", STATUS_NEG_4XX, "STATUS_NEG_5XX", STATUS_NEG_5XX));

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
                    inst.append(PromptLibrary.render("interactive/enriched_prompt", "part16", "label", label));
                } else {
                    inst.append(PromptLibrary.get("interactive/enriched_prompt", "part17"));
                }
                break;

            case "boundary":
                inst.append(PromptLibrary.render("interactive/enriched_prompt", "part18", "label", label));
                if (opt.epType == EpType.POSITIVE) {
                    inst.append(PromptLibrary.get("interactive/enriched_prompt", "part19"));
                } else if (opt.epType == EpType.NEGATIVE_4XX) {
                    inst.append(PromptLibrary.get("interactive/enriched_prompt", "part20"));
                }
                break;

            case "query_param":
                inst.append(PromptLibrary.render("interactive/enriched_prompt", "part21", "label", label));
                if (opt.epType == EpType.POSITIVE) {
                    inst.append(PromptLibrary.get("interactive/enriched_prompt", "part22"));
                } else if (opt.epType == EpType.NEGATIVE_4XX) {
                    inst.append(PromptLibrary.get("interactive/enriched_prompt", "part23"));
                }
                break;

            case "invalid":
                inst.append(PromptLibrary.render("interactive/enriched_prompt", "part24", "label", label));
                if (opt.epType == EpType.NEGATIVE_5XX) {
                    // 純 HTTP 語義判斷：只看 option.value 和 label 有沒有 4xx 相關的
                    // HTTP 標準詞彙，不依賴任何 API 特定業務詞彙（code / resource 等）
                    boolean isClientError = isClientErrorMisclassifiedAs5xx(opt.value, label);
                    if (isClientError) {
                        inst.append(PromptLibrary.render("interactive/enriched_prompt", "part25", "STATUS_NEG_4XX", STATUS_NEG_4XX));
                    } else {
                        inst.append(PromptLibrary.render("interactive/enriched_prompt", "part26", "STATUS_NEG_5XX", STATUS_NEG_5XX));
                    }
                } else if (opt.epType == EpType.NEGATIVE_4XX) {
                    inst.append(PromptLibrary.render("interactive/enriched_prompt", "part27", "STATUS_NEG_4XX", STATUS_NEG_4XX));
                }
                break;

            case "server":
                if (opt.epType == EpType.NEGATIVE_5XX) {
                    inst.append(PromptLibrary.render("interactive/enriched_prompt", "part28", "STATUS_NEG_5XX", STATUS_NEG_5XX, "label", label));
                } else {
                    inst.append(PromptLibrary.get("interactive/enriched_prompt", "part29"));
                }
                break;

            default:
                // 未知 topic：把 label 直接送出
                inst.append(PromptLibrary.render("interactive/enriched_prompt", "part30", "label", label, "value2", opt.epType.name()));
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
     *   - "invalid code"、"invalid resource" 等業務詞彙 → 不泛化，已刪除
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

    private static boolean freeTextMentions4xx(String text) {
        String lower = text.toLowerCase();
        return lower.contains("404") || lower.contains("400")
                || lower.contains("4xx") || lower.contains("not found")
                || lower.contains("invalid") || lower.contains("client error");
    }

    /** 自由輸入是不是在說 5xx（同時提到 4xx 就當成在講 4xx）。 */
    private static boolean freeTextMeans5xx(String text) {
        String lower = text.toLowerCase();
        boolean mentions5xx = lower.contains("500") || lower.contains("5xx")
                || lower.contains("server error") || lower.contains("crash");
        return mentions5xx && !freeTextMentions4xx(text);
    }

    /** 自由輸入（非選項）的文字指令翻譯 */
    private String buildFreeTextInstruction(String topic, String text) {
        boolean mentions4xx = freeTextMentions4xx(text);

        StringBuilder inst = new StringBuilder();
        inst.append(PromptLibrary.render("interactive/enriched_prompt", "part31", "text", text));
        if (freeTextMeans5xx(text)) {
            inst.append(PromptLibrary.render("interactive/enriched_prompt", "part32", "STATUS_NEG_5XX", STATUS_NEG_5XX));
        } else if (mentions4xx) {
            inst.append(PromptLibrary.render("interactive/enriched_prompt", "part33", "STATUS_NEG_4XX", STATUS_NEG_4XX));
        } else {
            inst.append(PromptLibrary.get("interactive/enriched_prompt", "part34"));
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
        // 有多個候選時選端點最多的，和主流程看同一份規格
        String best = null;
        int bestCount = 0;
        for (FileData file : fileDataList) {
            int count = SwaggerSpec.parse(file.getContent()).endpoints().size();
            if (count > bestCount) {
                best = file.getContent();
                bestCount = count;
            }
        }
        if (best != null) return best;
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