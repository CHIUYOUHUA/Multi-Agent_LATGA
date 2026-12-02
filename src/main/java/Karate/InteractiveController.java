package Karate;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * InteractiveController v2.0
 *
 * ✅ v2.0 新增端點：
 *
 *   GET  /api/latga/interactive/eq-classes/{sessionId}
 *        → 取得各問題的選項（含 EP 類別），供前端渲染 checkbox 表單
 *
 *   POST /api/latga/interactive/answer-ep/{sessionId}
 *        → 提交答案 + 使用者選擇的 EP 類別（支援多選 checkbox 結果）
 *
 * ✅ 現有端點（維持原介面，向下相容）：
 *
 *   GET  /api/latga/interactive/questions/{sessionId}    — 取得問題列表（含選項）
 *   POST /api/latga/interactive/answer/{sessionId}       — 提交一個問題的答案
 *   POST /api/latga/interactive/skip/{sessionId}         — 跳過對話式驗證
 *   GET  /api/latga/interactive/status/{sessionId}       — 查詢完成狀態
 *   GET  /api/latga/interactive/checklist/{sessionId}    — 輪詢 Scenario 勾選清單
 *   POST /api/latga/interactive/checklist/{sessionId}    — 提交勾選結果
 *
 * ════════════════════════════════════════════════════════════════════════════
 * 等價劃分斷言規則（前端說明用）
 * ════════════════════════════════════════════════════════════════════════════
 *   POSITIVE     → Then match [200, 201, 202, 204] contains responseStatus
 *   NEGATIVE_4XX → Then match [400, 401, 403, 404, 405, 422, 429] contains responseStatus
 *   NEGATIVE_5XX → Then match [500, 502, 503] contains responseStatus
 *   ❌ 禁止混合 4xx 和 5xx（不同等價類別）
 * ════════════════════════════════════════════════════════════════════════════
 */
@RestController
@RequestMapping("/api/latga/interactive")
public class InteractiveController {

    // ────────────────────────────────────────────────────────────────────────
    // GET /questions/{sessionId} — 取得問題列表（v2.0：含選項與 EP 類別）
    // ────────────────────────────────────────────────────────────────────────

    @GetMapping("/questions/{sessionId}")
    public ResponseEntity<Map<String, Object>> getQuestions(@PathVariable String sessionId) {
        Karate.InteractiveValidator.InteractiveSession session =
                Karate.InteractiveValidator.getSession(sessionId);

        if (session == null) {
            Map<String, Object> pending = new LinkedHashMap<>();
            pending.put("sessionId", sessionId);
            pending.put("questions", Collections.emptyList());
            pending.put("totalQuestions", 0);
            pending.put("answeredCount", 0);
            pending.put("completed", false);
            pending.put("status", "pending");
            return ResponseEntity.ok(pending);
        }

        List<Map<String, Object>> questionList = new ArrayList<>();
        for (Karate.InteractiveValidator.Question q : session.questions) {
            Map<String, Object> qMap = new LinkedHashMap<>();
            qMap.put("id",       q.id);
            qMap.put("topic",    q.topic);
            qMap.put("text",     q.text);
            qMap.put("hint",     q.hint != null ? q.hint : "");
            qMap.put("required", q.required);
            qMap.put("answered", session.answers.containsKey(q.id));

            // v2.0：附帶選項（含 EP 類別）
            List<Map<String, String>> optionList = new ArrayList<>();
            for (Karate.InteractiveValidator.QuestionOption opt : q.options) {
                Map<String, String> optMap = new LinkedHashMap<>();
                optMap.put("value",  opt.value);
                optMap.put("label",  opt.label);
                optMap.put("epType", opt.epType.name());   // POSITIVE / NEGATIVE_4XX / NEGATIVE_5XX
                optMap.put("assertion", epTypeToAssertion(opt.epType));
                optionList.add(optMap);
            }
            qMap.put("options", optionList);

            questionList.add(qMap);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessionId",      sessionId);
        result.put("questions",      questionList);
        result.put("totalQuestions", session.questions.size());
        result.put("answeredCount",  session.answers.size());
        result.put("completed",      session.isCompleted());
        result.put("status",         session.isCompleted() ? "completed" : "waiting");

        // v2.0：附帶斷言規則說明（前端顯示用）
        result.put("assertionRules", buildAssertionRulesMap());

        return ResponseEntity.ok(result);
    }

    // ────────────────────────────────────────────────────────────────────────
    // GET /eq-classes/{sessionId} — 取得等價劃分類別（新端點）
    // ────────────────────────────────────────────────────────────────────────

    /**
     * v2.0 新端點。前端在問答面板頂部顯示等價劃分規則說明與斷言對照表。
     *
     * 回傳：
     *   {
     *     "sessionId": "...",
     *     "epClasses": [
     *       { "type": "POSITIVE",     "label": "正向測試",       "assertion": "match [200, 201, 202, 204]...", "color": "success" },
     *       { "type": "NEGATIVE_4XX", "label": "負向 — 用戶端錯誤", "assertion": "match [400, 401, 403, 404, ...]...", "color": "warning" },
     *       { "type": "NEGATIVE_5XX", "label": "負向 — 伺服器錯誤", "assertion": "match [500, 502, 503]...", "color": "danger"  }
     *     ],
     *     "rule": "4xx 和 5xx 屬於不同等價類別，Scenario 必須分開，不可混合斷言"
     *   }
     */
    @GetMapping("/eq-classes/{sessionId}")
    public ResponseEntity<Map<String, Object>> getEqClasses(@PathVariable String sessionId) {
        List<Map<String, Object>> classes = new ArrayList<>();

        Map<String, Object> pos = new LinkedHashMap<>();
        pos.put("type",      "POSITIVE");
        pos.put("label",     "正向測試（合法輸入）");
        pos.put("assertion", Karate.InteractiveValidator.STATUS_POSITIVE);
        pos.put("color",     "success");
        pos.put("badge",     "2xx");
        pos.put("examples",  List.of("合法邊界值", "正常業務流程", "有效枚舉值"));
        classes.add(pos);

        Map<String, Object> neg4 = new LinkedHashMap<>();
        neg4.put("type",      "NEGATIVE_4XX");
        neg4.put("label",     "負向 — 用戶端錯誤");
        neg4.put("assertion", Karate.InteractiveValidator.STATUS_NEG_4XX);
        neg4.put("color",     "warning");
        neg4.put("badge",     "4xx");
        neg4.put("examples",  List.of("無效格式輸入", "不存在的資源", "超出邊界的值", "空字串/缺少必填", "未授權"));
        classes.add(neg4);

        Map<String, Object> neg5 = new LinkedHashMap<>();
        neg5.put("type",      "NEGATIVE_5XX");
        neg5.put("label",     "負向 — 伺服器錯誤");
        neg5.put("assertion", Karate.InteractiveValidator.STATUS_NEG_5XX);
        neg5.put("color",     "danger");
        neg5.put("badge",     "5xx");
        neg5.put("examples",  List.of("服務崩潰", "第三方依賴失敗", "資料庫異常"));
        classes.add(neg5);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessionId", sessionId);
        result.put("epClasses", classes);
        result.put("rule",      "4xx 和 5xx 屬於不同等價類別，每個 Scenario 只能使用其中一種斷言");
        result.put("forbidden", Karate.InteractiveValidator.STATUS_NEG_MIXED_FORBIDDEN
                + "  ← ❌ 這樣寫會違反等價類別分組原則");

        return ResponseEntity.ok(result);
    }

    // ────────────────────────────────────────────────────────────────────────
    // POST /answer/{sessionId} — 提交答案（原版，維持相容）
    // ────────────────────────────────────────────────────────────────────────

    @PostMapping("/answer/{sessionId}")
    public ResponseEntity<Map<String, Object>> submitAnswer(
            @PathVariable String sessionId,
            @RequestBody Map<String, String> body) {

        String questionId = body.get("questionId");
        String answerText = body.get("answer");

        if (questionId == null || answerText == null) {
            return ResponseEntity.badRequest().body(
                    Map.of("error", "questionId 和 answer 不能為空"));
        }

        Karate.InteractiveValidator.InteractiveSession session =
                Karate.InteractiveValidator.getSession(sessionId);

        if (session == null) {
            return ResponseEntity.ok(Map.of(
                    "sessionId",  sessionId,
                    "questionId", questionId,
                    "accepted",   true,
                    "completed",  true,
                    "note",       "Session 已結束，答案已忽略"
            ));
        }

        Karate.InteractiveValidator.submitAnswer(sessionId, questionId, answerText.trim());

        long totalRequired = session.questions.stream().filter(q -> q.required).count();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessionId",    sessionId);
        result.put("questionId",   questionId);
        result.put("accepted",     true);
        result.put("answeredCount",session.answers.size());
        result.put("totalRequired",totalRequired);
        result.put("completed",    session.isCompleted());

        return ResponseEntity.ok(result);
    }

    // ────────────────────────────────────────────────────────────────────────
    // POST /answer-ep/{sessionId} — 提交答案 + EP 類別選擇（v2.0 新端點）
    // ────────────────────────────────────────────────────────────────────────

    /**
     * v2.0 新端點：前端 checkbox 表單提交。
     *
     * Body (JSON):
     * {
     *   "questionId": "Q2",
     *   "answer": "不存在的 resource 回傳 404",
     *   "selectedOptions": ["not_exist_404"],         // 使用者勾選的選項 value（可多選）
     *   "epTypes": ["NEGATIVE_4XX"]                   // 使用者選定的 EP 類別（可多選）
     * }
     *
     * 後端將 epTypes 列表加入答案文字前綴，讓 LLM 重新生成時能明確知道斷言分組。
     *
     * 回傳：
     * {
     *   "sessionId": "...",
     *   "questionId": "Q2",
     *   "accepted": true,
     *   "epTypes": ["NEGATIVE_4XX"],
     *   "assertions": { "NEGATIVE_4XX": "match [400, 401, 403, 404, ...] contains responseStatus" },
     *   "answeredCount": 2,
     *   "totalRequired": 5,
     *   "completed": false
     * }
     */
    @PostMapping("/answer-ep/{sessionId}")
    public ResponseEntity<Map<String, Object>> submitAnswerEp(
            @PathVariable String sessionId,
            @RequestBody Map<String, Object> body) {

        String questionId = (String) body.get("questionId");
        String answerText = (String) body.getOrDefault("answer", "");

        @SuppressWarnings("unchecked")
        List<String> epTypes = (List<String>) body.getOrDefault("epTypes", Collections.emptyList());

        @SuppressWarnings("unchecked")
        List<String> selectedOptions = (List<String>) body.getOrDefault("selectedOptions", Collections.emptyList());

        if (questionId == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "questionId 不能為空"));
        }

        Karate.InteractiveValidator.InteractiveSession session =
                Karate.InteractiveValidator.getSession(sessionId);

        if (session == null) {
            return ResponseEntity.ok(Map.of(
                    "sessionId",  sessionId,
                    "questionId", questionId,
                    "accepted",   true,
                    "completed",  true,
                    "note",       "Session 已結束，答案已忽略"
            ));
        }

        // 組合答案文字（將 EP 類別標記嵌入，讓 LLM 能夠正確分組）
        StringBuilder enrichedAnswer = new StringBuilder(answerText.trim());
        if (!epTypes.isEmpty()) {
            enrichedAnswer.append(" [EP類別:");
            enrichedAnswer.append(String.join(",", epTypes));
            enrichedAnswer.append("]");
        }
        if (!selectedOptions.isEmpty()) {
            enrichedAnswer.append(" [選項:");
            enrichedAnswer.append(String.join(",", selectedOptions));
            enrichedAnswer.append("]");
        }

        Karate.InteractiveValidator.submitAnswer(sessionId, questionId, enrichedAnswer.toString());

        // 回傳各 EP 類別對應的斷言（前端顯示確認用）
        Map<String, String> assertionMap = new LinkedHashMap<>();
        for (String epType : epTypes) {
            try {
                Karate.InteractiveValidator.EpType ep =
                        Karate.InteractiveValidator.EpType.valueOf(epType);
                assertionMap.put(epType, epTypeToAssertion(ep));
            } catch (IllegalArgumentException ignored) {}
        }

        long totalRequired = session.questions.stream().filter(q -> q.required).count();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessionId",      sessionId);
        result.put("questionId",     questionId);
        result.put("accepted",       true);
        result.put("epTypes",        epTypes);
        result.put("assertions",     assertionMap);
        result.put("answeredCount",  session.answers.size());
        result.put("totalRequired",  totalRequired);
        result.put("completed",      session.isCompleted());

        return ResponseEntity.ok(result);
    }

    // ────────────────────────────────────────────────────────────────────────
    // POST /skip/{sessionId} — 跳過整個對話
    // ────────────────────────────────────────────────────────────────────────

    @PostMapping("/skip/{sessionId}")
    public ResponseEntity<Map<String, Object>> skipSession(@PathVariable String sessionId) {
        Karate.InteractiveValidator.InteractiveSession session =
                Karate.InteractiveValidator.getSession(sessionId);

        if (session == null) {
            return ResponseEntity.ok(Map.of(
                    "sessionId", sessionId,
                    "skipped",   true,
                    "message",   "Session 不存在或已結束"
            ));
        }

        Karate.InteractiveValidator.skipSession(sessionId);

        return ResponseEntity.ok(Map.of(
                "sessionId", sessionId,
                "skipped",   true,
                "message",   "已跳過對話式驗證，將使用 Swagger 預設定義繼續"
        ));
    }

    // ────────────────────────────────────────────────────────────────────────
    // GET /status/{sessionId} — 查詢完成狀態
    // ────────────────────────────────────────────────────────────────────────

    @GetMapping("/status/{sessionId}")
    public ResponseEntity<Map<String, Object>> getStatus(@PathVariable String sessionId) {
        Karate.InteractiveValidator.InteractiveSession session =
                Karate.InteractiveValidator.getSession(sessionId);

        if (session == null) {
            return ResponseEntity.ok(Map.of(
                    "sessionId", sessionId,
                    "exists",    false,
                    "completed", true
            ));
        }

        return ResponseEntity.ok(Map.of(
                "sessionId",      sessionId,
                "exists",         true,
                "completed",      session.isCompleted(),
                "answeredCount",  session.answers.size(),
                "totalQuestions", session.questions.size()
        ));
    }

    // ────────────────────────────────────────────────────────────────────────
    // GET /checklist/{sessionId} — 輪詢 Scenario 清單
    // ────────────────────────────────────────────────────────────────────────

    @GetMapping("/checklist/{sessionId}")
    public ResponseEntity<Map<String, Object>> pollChecklist(@PathVariable String sessionId) {
        String message = Karate.InteractiveValidator.pollChecklistMessage(sessionId);

        if (message == null) {
            return ResponseEntity.ok(Map.of(
                    "sessionId", sessionId,
                    "available", false
            ));
        }

        String jsonPayload = message.substring("CHECKLIST|".length());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessionId", sessionId);
        result.put("available", true);
        result.put("payload",   jsonPayload);
        return ResponseEntity.ok(result);
    }

    // ────────────────────────────────────────────────────────────────────────
    // POST /checklist/{sessionId} — 提交勾選結果
    // ────────────────────────────────────────────────────────────────────────

    @PostMapping("/checklist/{sessionId}")
    public ResponseEntity<Map<String, Object>> submitChecklistSelection(
            @PathVariable String sessionId,
            @RequestBody Map<String, String> body) {

        String selection = body.getOrDefault("selection", "NONE");
        Karate.InteractiveValidator.submitChecklistSelection(sessionId, selection);

        return ResponseEntity.ok(Map.of(
                "sessionId", sessionId,
                "accepted",  true,
                "selection", selection,
                "message",   "勾選結果已提交，後端將繼續 AI 修復流程"
        ));
    }

    // ════════════════════════════════════════════════════════════════════════
    // v3.0 新端點：Endpoint 分組問答（每個 Endpoint 逐一問答）
    // ════════════════════════════════════════════════════════════════════════

    /**
     * GET /ep-questions/{sessionId}
     *
     * 前端輪詢取得「當前要回答的 Endpoint」資訊。
     *
     * 回傳：
     * {
     *   "sessionId": "...",
     *   "ready": false,          ← LLM 還在生成問題
     *   "allDone": false,
     *   "currentGroup": {
     *     "groupIndex": 0,
     *     "endpointKey": "GET /resources/{id}/images",
     *     "method": "GET",
     *     "path": "/resources/{id}/images",
     *     "totalGroups": 3,
     *     "questions": [{ "id":"Q1","topic":"...","text":"...","hint":"...","options":[...] }]
     *   }
     * }
     */
    @GetMapping("/ep-questions/{sessionId}")
    public ResponseEntity<Map<String, Object>> getEndpointQuestion(
            @PathVariable String sessionId) {

        Karate.InteractiveValidator.EndpointQaSession session =
                Karate.InteractiveValidator.getEndpointQaSession(sessionId);

        if (session == null) {
            // Session 尚未建立（LLM 還在生成）
            return ResponseEntity.ok(Map.of(
                    "sessionId", sessionId,
                    "ready",     false,
                    "allDone",   false
            ));
        }

        boolean allDone = session.isAllGroupsDone();
        if (allDone) {
            return ResponseEntity.ok(Map.of(
                    "sessionId", sessionId,
                    "ready",     true,
                    "allDone",   true
            ));
        }

        int idx = session.currentGroupIndex;
        Karate.InteractiveValidator.EndpointQuestionGroup g = session.groups.get(idx);

        List<Map<String, Object>> qList = new ArrayList<>();
        for (Karate.InteractiveValidator.Question q : g.questions) {
            Map<String, Object> qm = new LinkedHashMap<>();
            qm.put("id",    q.id);
            qm.put("topic", q.topic);
            qm.put("text",  q.text);
            qm.put("hint",  q.hint != null ? q.hint : "");
            List<Map<String, String>> opts = new ArrayList<>();
            for (Karate.InteractiveValidator.QuestionOption o : q.options) {
                Map<String, String> om = new LinkedHashMap<>();
                om.put("value",     o.value);
                om.put("label",     o.label);
                om.put("epType",    o.epType.name());
                om.put("assertion", epTypeToAssertion(o.epType));
                opts.add(om);
            }
            qm.put("options", opts);
            qList.add(qm);
        }

        Map<String, Object> groupInfo = new LinkedHashMap<>();
        groupInfo.put("groupIndex",  idx);
        groupInfo.put("endpointKey", g.endpointKey);
        groupInfo.put("method",      g.method);
        groupInfo.put("path",        g.path);
        groupInfo.put("totalGroups", session.groups.size());
        groupInfo.put("questions",   qList);

        return ResponseEntity.ok(Map.of(
                "sessionId",    sessionId,
                "ready",        true,
                "allDone",      false,
                "currentGroup", groupInfo
        ));
    }

    /**
     * POST /ep-questions/{sessionId}/answer
     *
     * 前端提交當前 Endpoint 某個問題的回答（含 EP 類別）。
     *
     * Body:
     * {
     *   "groupIndex":      0,
     *   "questionId":      "Q1",
     *   "answer":          "resource 名稱最長 30 字元",
     *   "epTypes":         ["NEGATIVE_4XX"],
     *   "selectedOptions": ["toolong"]
     * }
     *
     * 回傳：
     * {
     *   "accepted": true,
     *   "groupCompleted": false,   ← true = 此 Endpoint 問完，前端切換到下一個
     *   "nextGroupIndex": 0,
     *   "allDone": false
     * }
     */
    @PostMapping("/ep-questions/{sessionId}/answer")
    public ResponseEntity<Map<String, Object>> submitEndpointAnswer(
            @PathVariable String sessionId,
            @RequestBody Map<String, Object> body) {

        int groupIndex = body.containsKey("groupIndex")
                ? ((Number) body.get("groupIndex")).intValue() : 0;
        String questionId = (String) body.get("questionId");
        String answerText = (String) body.getOrDefault("answer", "");

        @SuppressWarnings("unchecked")
        List<String> epTypes = (List<String>) body.getOrDefault("epTypes", Collections.emptyList());
        @SuppressWarnings("unchecked")
        List<String> selectedOptions =
                (List<String>) body.getOrDefault("selectedOptions", Collections.emptyList());

        if (questionId == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "questionId 不能為空"));
        }

        // 把 EP 類別嵌入答案文字（與舊版 answer-ep 一致）
        StringBuilder enriched = new StringBuilder(answerText.trim());
        if (!epTypes.isEmpty())
            enriched.append(" [EP類別:").append(String.join(",", epTypes)).append("]");
        if (!selectedOptions.isEmpty())
            enriched.append(" [選項:").append(String.join(",", selectedOptions)).append("]");

        boolean groupCompleted = Karate.InteractiveValidator.submitEndpointAnswer(
                sessionId, groupIndex, questionId, enriched.toString());

        Karate.InteractiveValidator.EndpointQaSession session =
                Karate.InteractiveValidator.getEndpointQaSession(sessionId);

        Map<String, Object> assertionMap = new LinkedHashMap<>();
        for (String ep : epTypes) {
            try {
                assertionMap.put(ep, epTypeToAssertion(
                        Karate.InteractiveValidator.EpType.valueOf(ep)));
            } catch (IllegalArgumentException ignored) {}
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("accepted",       true);
        result.put("groupIndex",     groupIndex);
        result.put("questionId",     questionId);
        result.put("groupCompleted", groupCompleted);
        result.put("nextGroupIndex", session != null ? session.currentGroupIndex : -1);
        result.put("allDone",        session == null || session.isAllGroupsDone());
        result.put("assertions",     assertionMap);
        return ResponseEntity.ok(result);
    }

    /**
     * POST /ep-questions/{sessionId}/skip-group
     *
     * 跳過當前 Endpoint 的所有問題，切換到下一個。
     * Body: { "groupIndex": 0 }
     */
    @PostMapping("/ep-questions/{sessionId}/skip-group")
    public ResponseEntity<Map<String, Object>> skipEndpointGroup(
            @PathVariable String sessionId,
            @RequestBody Map<String, Object> body) {

        int groupIndex = body.containsKey("groupIndex")
                ? ((Number) body.get("groupIndex")).intValue() : 0;

        Karate.InteractiveValidator.skipEndpointGroup(sessionId, groupIndex);

        Karate.InteractiveValidator.EndpointQaSession session =
                Karate.InteractiveValidator.getEndpointQaSession(sessionId);

        return ResponseEntity.ok(Map.of(
                "sessionId",     sessionId,
                "skipped",       true,
                "nextGroupIndex", session != null ? session.currentGroupIndex : -1,
                "allDone",       session == null || session.isAllGroupsDone()
        ));
    }

    /**
     * POST /ep-questions/{sessionId}/skip-all
     *
     * 跳過所有剩餘 Endpoint 問答，直接進入 LLM 計畫生成。
     */
    @PostMapping("/ep-questions/{sessionId}/skip-all")
    public ResponseEntity<Map<String, Object>> skipAllEndpointGroups(
            @PathVariable String sessionId) {

        Karate.InteractiveValidator.skipAllEndpointGroups(sessionId);
        return ResponseEntity.ok(Map.of(
                "sessionId", sessionId,
                "skipped",   true,
                "allDone",   true,
                "message",   "已跳過所有 Endpoint 問答，使用預設計畫繼續"
        ));
    }

    /** 將 EpType 轉換為對應的 Karate 斷言字串 */
    private String epTypeToAssertion(Karate.InteractiveValidator.EpType epType) {
        return switch (epType) {
            case POSITIVE     -> Karate.InteractiveValidator.STATUS_POSITIVE;
            case NEGATIVE_4XX -> Karate.InteractiveValidator.STATUS_NEG_4XX;
            case NEGATIVE_5XX -> Karate.InteractiveValidator.STATUS_NEG_5XX;
        };
    }

    /** 建立斷言規則說明 Map（供前端顯示） */
    private Map<String, Object> buildAssertionRulesMap() {
        Map<String, Object> rules = new LinkedHashMap<>();

        rules.put("POSITIVE",     Map.of(
                "assertion", Karate.InteractiveValidator.STATUS_POSITIVE,
                "label",     "正向測試（合法輸入）",
                "color",     "success",
                "badge",     "2xx"));

        rules.put("NEGATIVE_4XX", Map.of(
                "assertion", Karate.InteractiveValidator.STATUS_NEG_4XX,
                "label",     "負向 — 用戶端錯誤",
                "color",     "warning",
                "badge",     "4xx"));

        rules.put("NEGATIVE_5XX", Map.of(
                "assertion", Karate.InteractiveValidator.STATUS_NEG_5XX,
                "label",     "負向 — 伺服器錯誤",
                "color",     "danger",
                "badge",     "5xx"));

        rules.put("_forbidden",   Map.of(
                "assertion", Karate.InteractiveValidator.STATUS_NEG_MIXED_FORBIDDEN,
                "label",     "❌ 禁止混合 4xx + 5xx",
                "color",     "secondary",
                "badge",     "禁用"));

        return rules;
    }

}