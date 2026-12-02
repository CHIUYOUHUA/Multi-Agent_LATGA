package SwaggerEditor;

import java.util.List;

/**
 * 代表 LLM 在 Swagger 文件中偵測到的一個問題。
 *
 * 去重設計：
 *   dedupeKey = paramName + ":" + type（例如 "username:MISSING_DESCRIPTION"）
 *   若多個 endpoint 共享同一個 dedupeKey，只問一次，
 *   由 session 的 knowledgeBase 把答案自動套用到所有 endpoint。
 */
public class SwaggerIssue {

    public enum IssueType {
        MISSING_DESCRIPTION,
        MISSING_EXAMPLE,
        MISSING_ENUM,
        INVALID_TYPE,
        MISSING_REQUIRED,
        MISSING_RESPONSE_CODE,
        WRONG_FORMAT,
        MISSING_SCHEMA,
        OTHER
    }

    public enum Severity {
        ERROR,   // 違反規範
        WARNING, // 影響測試品質
        INFO     // 補充建議
    }

    /** 問題唯一識別碼：EP{epIdx}_I{issueIdx} */
    public final String id;

    /** 所屬 endpoint，例如 "POST /users" */
    public final String endpoint;

    /** 欄位位置描述，例如 "parameters[0].description" */
    public final String location;

    /**
     * 參數語意名稱，例如 "username"、"pageSize"、"response.404"。
     * 跨 endpoint 去重依靠此欄位 + type 組合。
     * 若無法識別則為空字串（不參與去重）。
     */
    public final String paramName;

    public final IssueType type;
    public final Severity severity;

    /** 給使用者看的問題描述 */
    public final String description;

    /** 給使用者看的問題文字 */
    public final String questionText;

    /** 快速選項（空 list = 開放輸入） */
    public final List<String> options;

    /** 是否允許跳過 */
    public final boolean skippable;

    /** LLM patch 用 JSON Pointer（RFC 6901） */
    public final String jsonPointer;

    /**
     * 去重 key：paramName + ":" + type
     * 空 paramName 的 issue 不進行去重（每次獨立詢問）。
     */
    public String dedupeKey() {
        if (paramName == null || paramName.isBlank()) return "";
        return paramName + ":" + type.name();
    }

    public SwaggerIssue(String id, String endpoint, String location,
                        String paramName,
                        IssueType type, Severity severity,
                        String description, String questionText,
                        List<String> options, boolean skippable,
                        String jsonPointer) {
        this.id           = id;
        this.endpoint     = endpoint;
        this.location     = location;
        this.paramName    = paramName != null ? paramName : "";
        this.type         = type;
        this.severity     = severity;
        this.description  = description;
        this.questionText = questionText;
        this.options      = options != null ? options : List.of();
        this.skippable    = skippable;
        this.jsonPointer  = jsonPointer;
    }

    @Override
    public String toString() {
        return String.format("[%s][%s] %s @ %s (%s) — %s",
                id, severity, type, endpoint, location, description);
    }
}
