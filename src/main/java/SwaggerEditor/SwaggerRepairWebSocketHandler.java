package SwaggerEditor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.*;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * WebSocket Handler：/ws/swagger-repair
 *
 * ── 流程 ─────────────────────────────────────────────────────────────────
 *
 *  START → [ANALYZING]
 *            LLM 一次分析所有問題
 *            LLM 一次批次生成所有問題+選項
 *          → ISSUES_FOUND（送問題數量給前端）
 *          → QUESTION（送第 1 題）
 *
 *  ANSWER（第 n 題）
 *    → 儲存答案
 *    → 還有問題 → QUESTION（送第 n+1 題）
 *    → 全部回答完 → [APPLYING]
 *                    逐題 patchYamlFragment 套用
 *                  → DONE（送修復後 Swagger）
 *
 *  SKIP_ALL → DONE（送原始 Swagger）
 *
 * ── Client → Server ──────────────────────────────────────────────────────
 *  { "type": "START",    "swagger": "..." }
 *  { "type": "ANSWER",   "questionId": "Q1", "answer": "acceptSuggestion" }
 *       answer = option value，或使用者自行輸入的文字，或 "skipThisIssue"
 *  { "type": "SKIP_ALL" }
 *
 * ── Server → Client ──────────────────────────────────────────────────────
 *  { "type": "ANALYZING" }
 *
 *  { "type": "ISSUES_FOUND",
 *    "issueCount":    5,
 *    "questionCount": 4 }
 *
 *  { "type": "QUESTION",
 *    "questionId":    "Q1",
 *    "questionIndex": 1,
 *    "totalQuestions": 4,
 *    "location":      "POST /users > parameters > username",
 *    "severity":      "MEDIUM",
 *    "questionText":  "username 缺少 description，建議值：...",
 *    "hint":          "可直接採用或自行輸入",
 *    "options": [
 *      { "value": "acceptSuggestion", "label": "採用建議值：..." },
 *      { "value": "customInput",      "label": "自行輸入" },
 *      { "value": "skipThisIssue",    "label": "跳過此問題" }
 *    ] }
 *
 *  { "type": "APPLYING" }
 *
 *  { "type": "DONE",
 *    "swagger": "完整修復後的 Swagger",
 *    "stats": { "patched": 3, "skipped": 1 } }
 *
 *  { "type": "NO_ISSUES" }
 *
 *  { "type": "ERROR", "message": "..." }
 */
@Component
public class SwaggerRepairWebSocketHandler extends TextWebSocketHandler {

    @Autowired
    private SwaggerRepairService repairService;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "swagger-repair-worker");
        t.setDaemon(true);
        return t;
    });

    // ── 生命週期 ──────────────────────────────────────────────────────────

    @Override
    public void afterConnectionEstablished(WebSocketSession ws) {
        System.out.println("[SwaggerRepair] 連線建立: " + ws.getId());
    }

    @Override
    public void afterConnectionClosed(WebSocketSession ws, CloseStatus status) {
        System.out.println("[SwaggerRepair] 連線關閉: " + ws.getId() + " | " + status);
        SwaggerRepairSession.remove(ws.getId());
    }

    @Override
    public void handleTransportError(WebSocketSession ws, Throwable ex) {
        System.err.println("[SwaggerRepair] 傳輸錯誤: " + ex.getMessage());
        SwaggerRepairSession.remove(ws.getId());
    }

    // ── 訊息路由 ──────────────────────────────────────────────────────────

    @Override
    protected void handleTextMessage(WebSocketSession ws, TextMessage message) {
        try {
            JsonNode msg = MAPPER.readTree(message.getPayload());
            switch (msg.path("type").asText()) {
                case "START"    -> handleStart(ws, msg);
                case "ANSWER"   -> handleAnswer(ws, msg);
                case "SKIP_ALL" -> handleSkipAll(ws);
                default         -> sendError(ws, "未知訊息類型");
            }
        } catch (Exception e) {
            sendError(ws, "訊息格式錯誤: " + e.getMessage());
        }
    }

    // ── START ─────────────────────────────────────────────────────────────

    private void handleStart(WebSocketSession ws, JsonNode msg) {
        String swagger = msg.path("swagger").asText();
        if (swagger.isBlank()) { sendError(ws, "swagger 不可為空"); return; }

        SwaggerRepairSession.remove(ws.getId());
        SwaggerRepairSession session = SwaggerRepairSession.create(ws.getId(), ws, swagger);

        send(ws, Map.of("type", "ANALYZING"));

        executor.submit(() -> {
            try {
                // 步驟 1：一次 LLM 分析所有問題
                System.out.println("[SwaggerRepair] 分析問題...");
                List<SwaggerRepairService.RepairIssue> issues =
                        repairService.analyzeIssues(swagger);
                session.issues.addAll(issues);

                if (issues.isEmpty()) {
                    send(ws, Map.of("type", "NO_ISSUES"));
                    session.state = SwaggerRepairSession.State.DONE;
                    return;
                }

                // 步驟 2：一次 LLM 批次生成所有問題+選項
                System.out.println("[SwaggerRepair] 批次生成問題...");
                List<SwaggerRepairService.RepairQuestion> questions =
                        repairService.generateQuestions(swagger, issues);
                session.questions.addAll(questions);

                if (questions.isEmpty()) {
                    send(ws, Map.of("type", "NO_ISSUES"));
                    session.state = SwaggerRepairSession.State.DONE;
                    return;
                }

                // 告知前端問題數量
                send(ws, Map.of(
                        "type",          "ISSUES_FOUND",
                        "issueCount",    issues.size(),
                        "questionCount", questions.size()
                ));

                // 送第一題
                session.state = SwaggerRepairSession.State.QUESTIONING;
                sendCurrentQuestion(ws, session);

            } catch (Exception e) {
                System.err.println("[SwaggerRepair] 分析失敗: " + e.getMessage());
                session.state = SwaggerRepairSession.State.ERROR;
                sendError(ws, "分析失敗: " + e.getMessage());
            }
        });
    }

    // ── ANSWER ────────────────────────────────────────────────────────────

    private void handleAnswer(WebSocketSession ws, JsonNode msg) {
        SwaggerRepairSession session = SwaggerRepairSession.get(ws.getId());
        if (session == null) { sendError(ws, "找不到 session"); return; }
        if (session.state != SwaggerRepairSession.State.QUESTIONING) {
            sendError(ws, "當前狀態不允許提交回答: " + session.state); return;
        }

        String questionId = msg.path("questionId").asText();
        String answer     = msg.path("answer").isNull() ? "skipThisIssue" : msg.path("answer").asText();
        if (answer.isBlank()) answer = "skipThisIssue";

        // 驗證 questionId 是否為當前題目
        SwaggerRepairService.RepairQuestion current = session.currentQuestion();
        if (current == null || !current.id.equals(questionId)) {
            sendError(ws, "questionId 不符：期待 " +
                    (current != null ? current.id : "null") + " 但收到 " + questionId);
            return;
        }

        session.answers.put(questionId, answer);
        session.currentQuestionIndex++;

        if (session.hasMoreQuestions()) {
            // 還有下一題，直接送（不呼叫 LLM）
            sendCurrentQuestion(ws, session);
        } else {
            // 全部回答完，開始套用
            applyAllAnswers(ws, session);
        }
    }

    // ── SKIP_ALL ──────────────────────────────────────────────────────────

    private void handleSkipAll(WebSocketSession ws) {
        SwaggerRepairSession session = SwaggerRepairSession.get(ws.getId());
        if (session == null) { sendError(ws, "找不到 session"); return; }
        session.state = SwaggerRepairSession.State.DONE;
        send(ws, Map.of(
                "type",    "DONE",
                "swagger", session.currentSwagger,
                "stats",   Map.of("patched", 0, "skipped", session.questions.size())
        ));
    }

    // ── 套用所有答案 ──────────────────────────────────────────────────────

    private void applyAllAnswers(WebSocketSession ws, SwaggerRepairSession session) {
        session.state = SwaggerRepairSession.State.APPLYING;
        send(ws, Map.of("type", "APPLYING"));

        executor.submit(() -> {
            try {
                String repaired = repairService.applyAnswers(
                        session.currentSwagger,
                        new ArrayList<>(session.questions),
                        session.answers
                );
                session.currentSwagger = repaired;
                session.state = SwaggerRepairSession.State.DONE;

                long patched = session.answers.values().stream()
                        .filter(a -> !"skipThisIssue".equals(a) && !a.isBlank()).count();
                long skipped = session.questions.size() - patched;

                send(ws, Map.of(
                        "type",    "DONE",
                        "swagger", repaired,
                        "stats",   Map.of("patched", patched, "skipped", skipped)
                ));

            } catch (Exception e) {
                System.err.println("[SwaggerRepair] applyAnswers 失敗: " + e.getMessage());
                session.state = SwaggerRepairSession.State.ERROR;
                sendError(ws, "套用失敗: " + e.getMessage());
            }
        });
    }

    // ── Send helpers ──────────────────────────────────────────────────────

    private void sendCurrentQuestion(WebSocketSession ws, SwaggerRepairSession session) {
        SwaggerRepairService.RepairQuestion q = session.currentQuestion();
        if (q == null) return;

        List<Map<String, String>> optList = q.options.stream().map(o -> Map.of(
                "value", o.value,
                "label", o.label
        )).toList();

        send(ws, Map.of(
                "type",           "QUESTION",
                "questionId",     q.id,
                "questionIndex",  session.currentQuestionIndex + 1,
                "totalQuestions", session.totalQuestions(),
                "location",       q.location,
                "severity",       q.severity,
                "questionText",   q.questionText,
                "hint",           q.hint,
                "options",        optList
        ));
    }

    private void sendError(WebSocketSession ws, String message) {
        send(ws, Map.of("type", "ERROR", "message", message));
    }

    private void send(WebSocketSession ws, Object payload) {
        try {
            if (!ws.isOpen()) return;
            ws.sendMessage(new TextMessage(MAPPER.writeValueAsString(payload)));
        } catch (Exception e) {
            System.err.println("[SwaggerRepair] 發送失敗: " + e.getMessage());
        }
    }
}
