package SwaggerEditor;

import org.springframework.web.socket.WebSocketSession;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * WebSocket 修復 session。
 *
 * 狀態機：
 *   ANALYZING → QUESTIONING → APPLYING → DONE / ERROR
 *
 * 流程：
 *   ANALYZING   一次 LLM 分析 + 一次 LLM 批次生成問題
 *   QUESTIONING 前端逐題顯示，使用者逐題回答（不呼叫 LLM）
 *   APPLYING    所有回答收到後，一次性 patchYamlFragment 套用
 *   DONE        回傳修復後 Swagger
 */
public class SwaggerRepairSession {

    public enum State { ANALYZING, QUESTIONING, APPLYING, DONE, ERROR }

    private static final Map<String, SwaggerRepairSession> SESSIONS = new ConcurrentHashMap<>();

    public static SwaggerRepairSession create(String id, WebSocketSession ws, String swagger) {
        SwaggerRepairSession s = new SwaggerRepairSession(id, ws, swagger);
        SESSIONS.put(id, s);
        return s;
    }
    public static SwaggerRepairSession get(String id)  { return SESSIONS.get(id); }
    public static void               remove(String id) { SESSIONS.remove(id); }

    // ── 欄位 ─────────────────────────────────────────────────────────────────
    public final  String           sessionId;
    public final  WebSocketSession ws;
    public final  Instant          createdAt = Instant.now();
    public final  String           originalSwagger;
    public volatile String         currentSwagger;
    public volatile State          state = State.ANALYZING;
    public volatile String         errorMessage;

    /** 分析出的問題清單 */
    public final List<SwaggerRepairService.RepairIssue>    issues    = new CopyOnWriteArrayList<>();

    /** 批次生成的問題清單 */
    public final List<SwaggerRepairService.RepairQuestion> questions = new CopyOnWriteArrayList<>();

    /** 使用者回答：questionId → selectedValue（或自行輸入文字） */
    public final Map<String, String> answers = new ConcurrentHashMap<>();

    /** 目前前端顯示到第幾題（0-based index） */
    public volatile int currentQuestionIndex = 0;

    /** 套用結果統計 */
    public volatile int patchedCount = 0;
    public volatile int skippedCount = 0;

    private SwaggerRepairSession(String id, WebSocketSession ws, String swagger) {
        this.sessionId       = id;
        this.ws              = ws;
        this.originalSwagger = swagger;
        this.currentSwagger  = swagger;
    }

    public boolean hasMoreQuestions() {
        return currentQuestionIndex < questions.size();
    }

    public SwaggerRepairService.RepairQuestion currentQuestion() {
        if (!hasMoreQuestions()) return null;
        return questions.get(currentQuestionIndex);
    }

    public int totalQuestions() {
        return questions.size();
    }
}
