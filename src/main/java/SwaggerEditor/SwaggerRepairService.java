package SwaggerEditor;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.*;

/**
 * Swagger 互動修復服務（v2.0 重寫）
 *
 * 參考 SwaggerCompletenessChecker 的正確架構：
 *
 *  1. analyzeIssues()          — 一次 LLM 呼叫，取得所有問題清單（§§ 格式）
 *  2. generateQuestions()      — 一次 LLM 呼叫，批次生成所有問題+選項+yamlFragment
 *  3. applyAnswers()           — 逐題用 patchYamlFragment() 外科手術式套用，
 *                                絕不讓 LLM 輸出整份 Swagger
 *
 * 關鍵改進：
 *  - 不再每輪呼叫 LLM 決定下一題（避免重複讀 Swagger、容易漏問）
 *  - patch 用 yamlFragment 直接 string 操作，不讓 LLM 輸出整份 Swagger
 *  - 跨 endpoint 相同問題用 dedupeKey 合併，只問一次
 */
@Service
public class SwaggerRepairService {

    @Autowired
    private ChatModel chatModel;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    // ════════════════════════════════════════════════════════════════════════
    // 資料結構
    // ════════════════════════════════════════════════════════════════════════

    /** 一個 Swagger 問題 */
    public static class RepairIssue {
        public final String id;           // "ISS_001"
        public final String category;     // MISSING_DESCRIPTION / MISSING_ENUM / MISSING_EXAMPLE / INVALID_TYPE / MISSING_RESPONSE_CODE / MISSING_SCHEMA / OTHER
        public final String endpoint;     // "POST /users"
        public final String location;     // "POST /users > parameters > username"
        public final String paramName;    // "username"（從 location 解析出的參數名，用於精準定位）
        public final String description;  // 人類可讀說明
        public final String severity;     // HIGH / MEDIUM / LOW
        public final String suggestion;   // LLM 建議的補充內容（YAML 片段）
        public final String dedupeKey;    // 去重 key（paramName:category），空 = 不去重

        public RepairIssue(String id, String category, String endpoint, String location,
                           String description, String severity, String suggestion, String dedupeKey) {
            this.id          = id;
            this.category    = category;
            this.endpoint    = endpoint;
            this.location    = location;
            this.paramName   = extractParamNameFromLocation(location);
            this.description = description;
            this.severity    = severity;
            this.suggestion  = suggestion;
            this.dedupeKey   = dedupeKey != null ? dedupeKey : "";
        }

        /**
         * 從 location 字串解析出參數名稱。
         * 格式："POST /users > parameters > username" → "username"
         *       "GET /foo > responses" → ""（沒有具體參數名）
         */
        private static String extractParamNameFromLocation(String location) {
            if (location == null) return "";
            int idx = location.lastIndexOf(" > parameters > ");
            if (idx >= 0) return location.substring(idx + " > parameters > ".length()).trim();
            idx = location.lastIndexOf(" > properties > ");
            if (idx >= 0) return location.substring(idx + " > properties > ".length()).trim();
            return "";
        }
    }

    /** 一個選項 */
    public static class RepairOption {
        public final String value;        // camelCase key
        public final String label;        // 顯示文字
        public final String yamlFragment; // 要 patch 的 YAML 片段

        public RepairOption(String value, String label, String yamlFragment) {
            this.value        = value;
            this.label        = label;
            this.yamlFragment = yamlFragment != null ? yamlFragment : "";
        }
    }


    /** 一道問題（對應一或多個 issue） */
    public static class RepairQuestion {
        public final String id;             // "Q1"
        public final String questionText;   // 顯示給使用者的問題
        public final String hint;           // 輔助說明
        public final String issueId;        // 對應的 RepairIssue.id
        public final String location;       // 用於 patch 定位
        public final String severity;
        public final String category;       // MISSING_DESCRIPTION / MISSING_ENUM / ... 用於決定 patch 策略
        public final String paramName;      // 從 RepairIssue 帶過來，patch 時精準定位用
        public final List<RepairOption> options;

        // 使用者選擇
        public volatile String answer = null;

        public RepairQuestion(String id, String questionText, String hint,
                              String issueId, String location, String severity,
                              List<RepairOption> options) {
            this(id, questionText, hint, issueId, location, severity, "", "", options);
        }

        public RepairQuestion(String id, String questionText, String hint,
                              String issueId, String location, String severity,
                              String category, String paramName,
                              List<RepairOption> options) {
            this.id           = id;
            this.questionText = questionText;
            this.hint         = hint;
            this.issueId      = issueId;
            this.location     = location;
            this.severity     = severity;
            this.category     = category != null ? category : "";
            this.paramName    = paramName != null ? paramName : "";
            this.options      = options != null ? options : new ArrayList<>();
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 1. 分析問題（一次 LLM 呼叫）
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 一次 LLM 呼叫分析整份 Swagger，回傳所有問題清單。
     * 已做去重：相同 dedupeKey 只保留第一個。
     */
    public List<RepairIssue> analyzeIssues(String swagger) {
        String prompt = buildAnalysisPrompt(swagger);
        String raw    = callLlm(prompt);
        List<RepairIssue> all = parseIssues(raw);

        // 去重：相同 dedupeKey 只保留第一個
        List<RepairIssue> deduped = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();
        for (RepairIssue issue : all) {
            if (issue.dedupeKey.isBlank() || seenKeys.add(issue.dedupeKey)) {
                deduped.add(issue);
            }
        }
        System.out.printf("[SwaggerRepair] 分析完成：%d 個問題（去重後 %d 個）%n",
                all.size(), deduped.size());
        return deduped;
    }

    private String buildAnalysisPrompt(String swagger) {
        return """
你是 Swagger/OpenAPI 文件品質分析師。分析以下 Swagger 文件，找出可以改善的問題。

【檢查項目（依優先序）】
HIGH：
  - POST/PUT/PATCH requestBody 缺少 schema
  - 缺少 4xx response 定義
  - parameters 缺少 type 或 schema

MEDIUM：
  - parameters 或 properties 缺少 description
  - 語意上明顯是有限集合的參數缺少 enum（如 status、type、role）
  - 已有 enum 但值明顯錯誤或不合理（例如數值範圍離譜、格式不一致、年份卻給出 20200 這種荒謬值）
    → 這種情況也用 category=MISSING_ENUM 回報，suggestion 填正確的 enum 清單
  - type 與實際用途不符（例如年份用 string 而非 integer）→ category=INVALID_TYPE
  - 缺少 example 值

LOW：
  - description 過短（少於 5 字）
  - 缺少 summary

【重要規則】
- 相同名稱的參數若在多個 endpoint 都有相同問題，dedupeKey 要一致（只會問一次）
- dedupeKey 格式：paramName:category（例如 "username:MISSING_DESCRIPTION"）
- 若參數名稱跨 endpoint 不同則 dedupeKey 留空（每個獨立問）
- 若文件沒有任何問題，輸出 NO_ISSUES
- **location 格式為強制規定**，系統會用此欄位解析參數名稱以精準定位修改：
  - 參數相關問題：必須是 "{METHOD} {PATH} > parameters > {參數名稱}"
    例如："GET /users/{id} > parameters > id"
  - requestBody/response 相關問題：用 "{METHOD} {PATH} > responses" 或 "{METHOD} {PATH} > requestBody"
  - 絕對不要在 location 中省略 "> parameters > {名稱}" 這個結尾，否則系統無法定位欄位

【輸出格式（每行一個問題，欄位用 §§ 分隔，共 7 欄）】
ISS_001§§MISSING_DESCRIPTION§§POST /users§§POST /users > parameters > username§§username 參數缺少 description§§MEDIUM§§建議：使用者的登入名稱，3-20 字元§§username:MISSING_DESCRIPTION
ISS_002§§MISSING_ENUM§§GET /events/{year}§§GET /events/{year} > parameters > year§§year 的 enum 值不合理（20200、202 等非真實年份）§§MEDIUM§§建議改為合理年份範圍，例如：2020,2021,2022,2023,2024,2025§§year:MISSING_ENUM

欄位說明：
  欄1 = issue ID（ISS_001 起）
  欄2 = category（MISSING_DESCRIPTION / MISSING_ENUM / MISSING_EXAMPLE / INVALID_TYPE / MISSING_RESPONSE_CODE / MISSING_SCHEMA / OTHER）
  欄3 = endpoint（"POST /users"）
  欄4 = location（詳細位置，格式見上方規定）
  欄5 = description（說明缺少或錯誤什麼）
  欄6 = severity（HIGH / MEDIUM / LOW）
  欄7 = suggestion（建議的具體值；MISSING_ENUM 請用逗號分隔的合理值清單）
  欄8 = dedupeKey（可空）

Swagger 文件：
""" + swagger.substring(0, Math.min(swagger.length(), 8000));
    }

    private List<RepairIssue> parseIssues(String raw) {
        List<RepairIssue> result = new ArrayList<>();
        if (raw == null || raw.isBlank() || raw.contains("NO_ISSUES")) return result;

        for (String line : raw.split("\n")) {
            line = line.trim();
            if (!line.startsWith("ISS_")) continue;
            String[] p = line.split("§§", 8);
            if (p.length < 7) continue;

            String sev = p[5].trim().toUpperCase();
            if (!Set.of("HIGH","MEDIUM","LOW").contains(sev)) sev = "MEDIUM";

            result.add(new RepairIssue(
                    p[0].trim(), p[1].trim(), p[2].trim(), p[3].trim(),
                    p[4].trim(), sev,
                    p[6].trim(),
                    p.length >= 8 ? p[7].trim() : ""
            ));
        }
        System.out.println("[SwaggerRepair] 解析到 " + result.size() + " 個問題");
        return result;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 2. 批次生成問題+選項（一次 LLM 呼叫）
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 一次 LLM 呼叫，為所有 HIGH+MEDIUM 問題批次生成問題文字 + 選項 + yamlFragment。
     */
    public List<RepairQuestion> generateQuestions(String swagger, List<RepairIssue> issues) {
        // 只處理 HIGH + MEDIUM
        List<RepairIssue> targets = issues.stream()
                .filter(i -> !i.severity.equals("LOW"))
                .toList();
        if (targets.isEmpty()) return new ArrayList<>();

        String ctx = swagger.length() > 5000
                ? swagger.substring(0, 5000) + "\n... (truncated)"
                : swagger;

        StringBuilder issueSb = new StringBuilder();
        for (int i = 0; i < targets.size(); i++) {
            RepairIssue iss = targets.get(i);
            issueSb.append("Q").append(i + 1)
                    .append(" [").append(iss.severity).append("] ")
                    .append(iss.location).append(" — ").append(iss.description).append("\n");
            if (!iss.suggestion.isBlank()) {
                issueSb.append("  LLM 建議值: ").append(iss.suggestion.replace("\n", " ")).append("\n");
            }
        }

        String prompt = """
你是 Swagger 文件修復助理。為以下每個問題生成一道確認問題和 2~3 個修復選項。

【重要】
選項的「值」欄位（第4個欄位）必須是可直接套用的**純值**，不是 YAML 片段：
  - MISSING_DESCRIPTION → 純文字描述，例如："使用者的登入名稱，3-20 字元"
  - MISSING_ENUM        → 逗號分隔的合理值清單，例如："active,inactive,pending"
  - MISSING_EXAMPLE     → 單一範例值，例如："john_doe123"
  - INVALID_TYPE        → 單一 type 字串，例如："integer"
  - WRONG_FORMAT        → 單一 format 字串，例如："date-time"
  - MISSING_RESPONSE_CODE → 逗號分隔的狀態碼，可選描述，例如："400:Bad request,404:Not found"
  - MISSING_SCHEMA      → 簡短描述 requestBody 用途，例如："包含使用者註冊資料的物件"
❌ 絕對不要輸出 YAML 縮排格式（如 "  description: xxx"），只給純值本身
❌ 絕對不要修改或提及任何 API 路徑

【Swagger 文件片段】
""" + ctx + """

【問題清單】
""" + issueSb + """

【輸出格式】
每個問題一個區塊，使用以下行格式：
QUESTION§§Qx§§問題文字（說明建議修改什麼，並顯示建議值）§§提示
OPT§§Qx§§acceptSuggestion§§採用建議值：{建議值的顯示文字}§§{純值}
OPT§§Qx§§customInput§§自行輸入§§
OPT§§Qx§§skipThisIssue§§跳過此問題§§

規則：
- 第一個選項必須是「acceptSuggestion」，第4欄是顯示文字，第5欄是上方規定的純值格式
- 第二個選項固定是「customInput」（自行輸入，第5欄留空）
- 最後一個選項固定是「skipThisIssue」（跳過，第5欄留空）

【範例】
QUESTION§§Q1§§POST /users 的 username 參數缺少 description，建議值：使用者的登入名稱，3-20 字元§§可直接採用或自行輸入
OPT§§Q1§§acceptSuggestion§§採用建議值：使用者的登入名稱，3-20 字元§§使用者的登入名稱，3-20 字元
OPT§§Q1§§customInput§§自行輸入§§
OPT§§Q1§§skipThisIssue§§跳過此問題§§

QUESTION§§Q2§§GET /events/{year} 的 year 參數 enum 值不合理（20200, 202），建議改為合理年份§§可直接採用或自行輸入
OPT§§Q2§§acceptSuggestion§§採用建議值：2020,2021,2022,2023,2024,2025§§2020,2021,2022,2023,2024,2025
OPT§§Q2§§customInput§§自行輸入§§
OPT§§Q2§§skipThisIssue§§跳過此問題§§
""";

        try {
            System.out.println("[SwaggerRepair] 批次生成 " + targets.size() + " 道問題...");
            String raw = callLlm(prompt);
            return parseQuestions(targets, raw);
        } catch (Exception e) {
            System.err.println("[SwaggerRepair] 問題生成失敗: " + e.getMessage());
            return buildFallbackQuestions(targets);
        }
    }

    private List<RepairQuestion> parseQuestions(List<RepairIssue> issues, String raw) {
        Map<String, String> qTexts = new LinkedHashMap<>();
        Map<String, String> qHints = new LinkedHashMap<>();
        Map<String, List<RepairOption>> qOpts = new LinkedHashMap<>();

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
                            .add(new RepairOption(val, lbl, frag));
                }
            }
        }

        List<RepairQuestion> result = new ArrayList<>();
        for (int i = 0; i < issues.size(); i++) {
            RepairIssue iss = issues.get(i);
            String qid  = "Q" + (i + 1);
            List<RepairOption> opts = qOpts.getOrDefault(qid, new ArrayList<>());
            // 確保「跳過」選項存在
            if (opts.stream().noneMatch(o -> "skipThisIssue".equals(o.value))) {
                opts.add(new RepairOption("skipThisIssue", "跳過此問題", ""));
            }
            result.add(new RepairQuestion(
                    qid,
                    qTexts.getOrDefault(qid, iss.description),
                    qHints.getOrDefault(qid, ""),
                    iss.id, iss.location, iss.severity,
                    iss.category, iss.paramName,
                    opts
            ));
        }
        System.out.println("[SwaggerRepair] 解析完成：" + result.size() + " 道問題");
        return result;
    }

    private List<RepairQuestion> buildFallbackQuestions(List<RepairIssue> issues) {
        List<RepairQuestion> result = new ArrayList<>();
        for (int i = 0; i < issues.size(); i++) {
            RepairIssue iss = issues.get(i);
            String qid = "Q" + (i + 1);
            List<RepairOption> opts = List.of(
                    new RepairOption("acceptSuggestion", "採用建議：" + iss.suggestion, iss.suggestion),
                    new RepairOption("customInput",      "自行輸入", ""),
                    new RepairOption("skipThisIssue",   "跳過此問題", "")
            );
            result.add(new RepairQuestion(qid, iss.description, "",
                    iss.id, iss.location, iss.severity,
                    iss.category, iss.paramName,
                    opts));
        }
        return result;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 3. 套用答案（外科手術式 patch，不呼叫 LLM 輸出整份 Swagger）
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 根據使用者的回答 patch Swagger。
     * answers: questionId → selectedOptionValue（或自行輸入的文字）
     *
     * v5.0 核心改變：全部題目回答完之後，只呼叫「一次」LLM
     * （generateBatchPatches），把所有有回答的題目一次性丟給 LLM，
     * 要求它針對每一題生成需要修改的 patch 內容，回傳一個 JSON 物件
     * （key = 題目 id，value = 該題目的 patch）。拿到批次結果後，
     * 用程式（applyPatchForQuestion）逐題找到對應節點覆蓋回去，
     * 過程中完全不再呼叫 LLM。
     */
    public String applyAnswers(String swagger,
                               List<RepairQuestion> questions,
                               Map<String, String> answers) {
        boolean isJson = swagger.trim().startsWith("{");

        if (!isJson) {
            return applyAnswersYamlFallback(swagger, questions, answers);
        }

        com.fasterxml.jackson.databind.node.ObjectNode root;
        try {
            root = (com.fasterxml.jackson.databind.node.ObjectNode) MAPPER.readTree(swagger);
        } catch (Exception e) {
            System.err.println("[SwaggerRepair] Swagger JSON 解析失敗，無法 patch: " + e.getMessage());
            return swagger;
        }

        // 篩出真正有回答（非 skip、非空白）的題目，並先解析出使用者要套用的值
        // （選項的話是選項本身的值/yamlFragment，自由輸入就是原文）
        List<RepairQuestion> answered = new ArrayList<>();
        Map<String, String> resolvedAnswers = new LinkedHashMap<>();
        for (RepairQuestion q : questions) {
            String selected = answers.getOrDefault(q.id, "skipThisIssue").trim();
            if ("skipThisIssue".equals(selected) || selected.isEmpty()) continue;
            String resolved = resolveValueToApply(q, selected);
            if (resolved == null || resolved.isBlank()) continue;
            answered.add(q);
            resolvedAnswers.put(q.id, resolved);
        }

        if (answered.isEmpty()) {
            System.out.println("[SwaggerRepair] 沒有任何題目需要套用，略過 LLM 呼叫");
            return swagger;
        }

        // ★ 唯一一次 LLM 呼叫：一次生成所有題目的 patch
        Map<String, JsonNode> patches = generateBatchPatches(root, answered, resolvedAnswers);

        // 在還沒修改 root 之前，先掃一次原始 swagger 字串，記錄「JSON Pointer → 原始行號」，
        // 之後每次覆蓋/刪除欄位都能反查出這個欄位原本在檔案裡的第幾行。
        Map<String, Integer> lineMap = buildLineMap(swagger);

        int patched = 0;
        for (RepairQuestion q : answered) {
            JsonNode patch = patches.get(q.id);
            if (patch == null || patch.isNull()) {
                System.err.printf("[SwaggerRepair] ⚠ %s 沒有對應的 patch（LLM 略過或解析失敗）%n", q.id);
                continue;
            }
            boolean ok = applyPatchForQuestion(root, q, patch, lineMap);
            if (ok) {
                patched++;
                System.out.printf("[SwaggerRepair] patch %s (%s)%n", q.id, q.location);
            } else {
                System.err.printf("[SwaggerRepair] ⚠ %s patch 套用失敗，找不到對應節點 (%s)%n", q.id, q.location);
            }
        }

        System.out.printf("[SwaggerRepair] applyAnswers 完成：%d/%d patch 成功（共 1 次 LLM 呼叫）%n",
                patched, questions.size());

        try {
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root);
        } catch (Exception e) {
            System.err.println("[SwaggerRepair] 序列化失敗: " + e.getMessage());
            return swagger;
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 原始檔行號對照表
    //
    // Jackson 的 JsonNode tree 不會保留原始檔案的行號資訊，所以要在還沒修改前，
    // 用 JsonParser 直接掃過原始 swagger 字串一次，記錄「每個 JSON Pointer 路徑
    // 對應到原始檔案第幾行」。之後每次覆蓋/刪除某個欄位時，
    // 只要算出那個欄位在 tree 裡的 JSON Pointer，就能反查出它在原始檔案的行號。
    //
    // 注意：只有「原始檔案裡已經存在」的欄位才查得到行號；
    // 新增的欄位（➕）原始檔案裡沒有對應行號，屬於正常情況。
    // ════════════════════════════════════════════════════════════════════════

    /** 掃描原始 swagger JSON 字串，建立「JSON Pointer → 原始行號」對照表 */
    private Map<String, Integer> buildLineMap(String jsonContent) {
        Map<String, Integer> map = new HashMap<>();
        try {
            JsonFactory factory = MAPPER.getFactory();
            try (JsonParser p = factory.createParser(jsonContent)) {
                if (p.nextToken() != null) {
                    walkLineMap(p, "", map);
                }
            }
        } catch (Exception e) {
            System.err.println("[SwaggerRepair] 建立原始檔行號對照表失敗，本次修復將不顯示行號: " + e.getMessage());
        }
        return map;
    }

    /** 遞迴走訪 JsonParser token，把目前路徑對應的行號記進 map，再往子節點遞迴 */
    private void walkLineMap(JsonParser p, String path, Map<String, Integer> map) throws java.io.IOException {
        JsonToken token = p.currentToken();
        if (token == null) return;
        map.put(path.isEmpty() ? "/" : path, p.currentLocation().getLineNr());

        if (token == JsonToken.START_OBJECT) {
            while (p.nextToken() != JsonToken.END_OBJECT) {
                String fieldName = p.getCurrentName();
                p.nextToken(); // 移到欄位值
                walkLineMap(p, path + "/" + escapeJsonPointer(fieldName), map);
            }
        } else if (token == JsonToken.START_ARRAY) {
            int idx = 0;
            while (p.nextToken() != JsonToken.END_ARRAY) {
                walkLineMap(p, path + "/" + idx, map);
                idx++;
            }
        }
        // 純量值：行號已記錄，不需再往下走
    }

    /** JSON Pointer（RFC 6901）欄位名稱轉義：~ → ~0，/ → ~1 */
    private String escapeJsonPointer(String s) {
        return s.replace("~", "~0").replace("/", "~1");
    }

    /**
     * 在 root 這棵 tree 裡，用「參照相等」找出 target 節點目前的 JSON Pointer 路徑。
     * 因為套用 patch 時我們手上拿到的是節點物件本身（例如某個 schema ObjectNode），
     * 而不是它的路徑字串，所以要反查一次才能對照到 buildLineMap() 記錄的原始行號。
     * 找不到就回傳 null（例如節點是這次修復過程中才新建立、原始檔案裡沒有的）。
     */
    private String findJsonPointer(JsonNode root, JsonNode target) {
        return findJsonPointerRec(root, target, "");
    }

    private String findJsonPointerRec(JsonNode current, JsonNode target, String path) {
        if (current == target) return path;
        if (current.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = current.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                String found = findJsonPointerRec(e.getValue(), target,
                        path + "/" + escapeJsonPointer(e.getKey()));
                if (found != null) return found;
            }
        } else if (current.isArray()) {
            for (int i = 0; i < current.size(); i++) {
                String found = findJsonPointerRec(current.get(i), target, path + "/" + i);
                if (found != null) return found;
            }
        }
        return null;
    }

    /** 給 log 用：把某個 JSON Pointer 反查成「（原始第 N 行）」字樣；查不到就回空字串 */
    private String lineInfo(Map<String, Integer> lineMap, String pointer) {
        if (lineMap == null || pointer == null) return "";
        Integer line = lineMap.get(pointer);
        return line != null ? String.format("（原始第 %d 行）", line) : "";
    }

    /**
     * 決定最終要套用的值：
     *  - 選了非 customInput 的選項 → 用該選項的 yamlFragment（若有），否則用選項本身的值
     *  - 選了 customInput 或自由輸入 → 直接用使用者輸入的文字（可能是 enum 清單、單值、描述文字等）
     */
    private String resolveValueToApply(RepairQuestion q, String selected) {
        Optional<RepairOption> matched = q.options.stream()
                .filter(o -> o.value.equals(selected)).findFirst();

        if (matched.isPresent() && !"customInput".equals(selected)) {
            RepairOption opt = matched.get();
            return !opt.yamlFragment.isBlank() ? opt.yamlFragment : opt.value;
        }
        // customInput 或非預期值：視為使用者自由輸入
        return selected;
    }

    /**
     * 呼叫「一次」LLM，把所有已回答的題目一次性送出，
     * 要求 LLM 針對每一題生成 patch 內容，依 category 決定 value 的格式：
     *   - MISSING_DESCRIPTION                          → value 是純文字字串
     *   - MISSING_RESPONSE_CODE                        → value 是物件 {"狀態碼":{"description":"..."}}
     *   - MISSING_SCHEMA                                → value 是完整 JSON schema 物件
     *   - 其他（ENUM/TYPE/FORMAT/EXAMPLE/OTHER）        → value 是 schema patch 物件（只放要變動的欄位，刪除用 null）
     * 回傳一個 JSON 物件：{ "Q1": ..., "Q2": ..., ... }，沒生成出來的題目可以不包含在內。
     */
    private Map<String, JsonNode> generateBatchPatches(
            com.fasterxml.jackson.databind.node.ObjectNode root,
            List<RepairQuestion> answered,
            Map<String, String> resolvedAnswers) {

        StringBuilder sb = new StringBuilder();
        for (RepairQuestion q : answered) {
            sb.append("---\n");
            sb.append("id: ").append(q.id).append("\n");
            sb.append("category: ").append(q.category).append("\n");
            sb.append("location: ").append(q.location).append("\n");
            sb.append("paramName: ").append(q.paramName.isBlank() ? "(無，整個 operation 層級)" : q.paramName).append("\n");
            sb.append("使用者回答: ").append(resolvedAnswers.get(q.id)).append("\n");

            // 附帶目前狀態當上下文，幫助 LLM 判斷該新增還是修改
            if (!q.paramName.isBlank()) {
                List<com.fasterxml.jackson.databind.node.ObjectNode> params =
                        findAllParametersByName(root, q.paramName);
                if (!params.isEmpty()) {
                    JsonNode schema = peekSchema(params.get(0));
                    sb.append("目前 schema: ")
                            .append(schema != null ? schema.toString() : "{}").append("\n");
                }
            } else {
                com.fasterxml.jackson.databind.node.ObjectNode operation = findOperation(root, q.location);
                if (operation != null && "MISSING_RESPONSE_CODE".equals(q.category)) {
                    JsonNode responses = operation.get("responses");
                    sb.append("目前 responses: ")
                            .append(responses != null ? responses.toString() : "{}").append("\n");
                }
            }
        }

        String prompt = """
你是 OpenAPI/JSON Schema 專家。以下是一批 Swagger 修復題目，每題使用者都已經回答。
請針對每一題生成「需要修改的 patch 內容」，並用一個 JSON 物件回傳所有結果，
key 是題目 id（如 "Q1"），value 是該題要套用的 patch，格式依 category 規定如下：

- category = MISSING_DESCRIPTION
  → value 是純文字字串（最終要填入的 description）

- category = MISSING_RESPONSE_CODE
  → value 是物件，key 是狀態碼字串（如 "404"），value 是 {"description":"..."}
  → 只放使用者回答提到、且「目前 responses」裡還沒有的狀態碼

- category = MISSING_SCHEMA
  → value 是完整 JSON schema 物件，例如：
    {"type":"object","properties":{"username":{"type":"string"}},"required":["username"]}

- 其他（MISSING_ENUM / INVALID_TYPE / WRONG_FORMAT / MISSING_EXAMPLE / OTHER）
  → value 是 schema patch 物件，只放需要新增/修改的欄位
  → 真的要刪除某欄位才設為 JSON null（例如 "format": null），不想動的欄位完全不要出現
  → 數值範圍描述（如「年份要在 2000 到 2099 之間」）要輸出 minimum/maximum，不要塞進 enum
  → ★ 不要刪除既有的 enum：若目前已有 enum 但新答案是範圍描述，只要輸出 minimum/maximum 即可，
    不需要也不要輸出 "enum": null —— 程式會自動保留 enum 裡原本合法的值，
    只把超出新範圍的壞值取樣替換成範圍內的新值
  → 永遠不要讓 minimum > maximum

★ 只生成「真的能判斷出具體值」的題目；若某題答案無法判斷出具體值，可以省略該題（不要硬掰）
★ 絕對不要輸出整份 Swagger，只輸出最外層的 JSON 物件本身，不要 markdown code fence、不要任何說明文字

【題目清單】
""" + sb + """

【輸出範例】
{"Q1":"使用者的登入名稱，3-20 字元","Q2":{"type":"integer","minimum":2000,"maximum":2099},"Q3":{"404":{"description":"Resource not found"}}}
""";

        try {
            System.out.println("[SwaggerRepair] 批次生成 " + answered.size() + " 題的 patch...");
            String raw = callLlm(prompt).trim();

            // ★★★ [可刪除區塊 START] 印出 LLM 原始未解析回應，方便排查 parse 失敗的情況 ★★★
            System.out.println("[SwaggerRepair] ----- LLM 原始回應（尚未解析） -----");
            System.out.println(raw);
            System.out.println("[SwaggerRepair] -----------------------------------");
            // ★★★ [可刪除區塊 END] ★★★

            if (raw.startsWith("```")) {
                raw = raw.replaceAll("^```[a-zA-Z]*\\s*", "").replaceAll("```\\s*$", "").trim();
            }
            int start = raw.indexOf('{');
            int end   = raw.lastIndexOf('}');
            if (start < 0 || end < 0 || end < start) {
                System.err.println("[SwaggerRepair] generateBatchPatches：LLM 回應非 JSON: " + raw);
                return Map.of();
            }
            raw = raw.substring(start, end + 1);

            JsonNode parsed = MAPPER.readTree(raw);
            Map<String, JsonNode> result = new LinkedHashMap<>();
            if (parsed instanceof com.fasterxml.jackson.databind.node.ObjectNode) {
                Iterator<Map.Entry<String, JsonNode>> fields =
                        ((com.fasterxml.jackson.databind.node.ObjectNode) parsed).fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> entry = fields.next();
                    result.put(entry.getKey(), entry.getValue());
                }
            }

            // ★ 把 LLM 這次批次生成的所有 patch 內容完整印出來，方便對照後續套用結果
            System.out.println("[SwaggerRepair] ===== LLM 批次生成的 patch（共 " + result.size() + " 題） =====");
            for (RepairQuestion q : answered) {
                JsonNode p = result.get(q.id);
                if (p != null) {
                    // ★★★ [可刪除區塊 START] 把 patch 用 pretty-print 印出，取代原本單行 compact JSON ★★★
                    String pretty;
                    try {
                        pretty = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(p);
                    } catch (Exception ex) {
                        pretty = p.toString(); // pretty-print 失敗就退回原本的單行輸出
                    }
                    System.out.printf("[SwaggerRepair]   %s (%s @ %s) →%n%s%n",
                            q.id, q.category, q.location, pretty);
                    // ★★★ [可刪除區塊 END]（若要恢復單行輸出，改回：
                    //      System.out.printf("[SwaggerRepair]   %s (%s @ %s) → %s%n", q.id, q.category, q.location, p);
                    //      ） ★★★
                } else {
                    System.out.printf("[SwaggerRepair]   %s (%s @ %s) → ⚠ LLM 未生成此題的 patch%n",
                            q.id, q.category, q.location);
                }
            }
            System.out.println("[SwaggerRepair] ==========================================");
            return result;
        } catch (Exception e) {
            System.err.println("[SwaggerRepair] generateBatchPatches 失敗: " + e.getMessage());
            return Map.of();
        }
    }

    /**
     * 把批次生成好的 patch（已經是現成的值/物件，不再呼叫 LLM）依 category
     * 分派到正確的節點，用 Jackson tree 操作寫回去。
     */
    private boolean applyPatchForQuestion(com.fasterxml.jackson.databind.node.ObjectNode root,
                                          RepairQuestion q, JsonNode patch,
                                          Map<String, Integer> lineMap) {
        String category = q.category == null ? "" : q.category;

        switch (category) {
            case "MISSING_RESPONSE_CODE": {
                if (!(patch instanceof com.fasterxml.jackson.databind.node.ObjectNode)) return false;
                com.fasterxml.jackson.databind.node.ObjectNode operation = findOperation(root, q.location);
                if (operation == null) return false;
                return mergeResponseCodePatch(root, operation, (com.fasterxml.jackson.databind.node.ObjectNode) patch, q.id, lineMap);
            }
            case "MISSING_SCHEMA": {
                if (!(patch instanceof com.fasterxml.jackson.databind.node.ObjectNode)) return false;
                com.fasterxml.jackson.databind.node.ObjectNode operation = findOperation(root, q.location);
                if (operation == null) return false;
                return patchRequestBodySchema(root, operation, (com.fasterxml.jackson.databind.node.ObjectNode) patch, q.id, lineMap);
            }
            case "MISSING_DESCRIPTION": {
                String desc = patch.isTextual() ? patch.asText() : patch.toString();
                if (desc == null || desc.isBlank()) return false;
                if (q.paramName.isBlank()) {
                    com.fasterxml.jackson.databind.node.ObjectNode operation = findOperation(root, q.location);
                    if (operation == null) return false;
                    JsonNode old = operation.get("description");
                    String opPointer = findJsonPointer(root, operation);
                    String descPointer = opPointer == null ? null : opPointer + "/description";
                    System.out.printf("[SwaggerRepair] %s 覆蓋 %s.description  原值: %s → 新值: \"%s\" %s%n",
                            q.id, q.location, old == null ? "(無)" : old.asText(), desc,
                            lineInfo(lineMap, descPointer));
                    operation.put("description", desc);
                    return true;
                }
                return applyDescriptionAcrossAllEndpoints(root, q.paramName, desc, q.id, lineMap);
            }
            default: {
                // MISSING_ENUM / INVALID_TYPE / WRONG_FORMAT / MISSING_EXAMPLE / OTHER
                if (!(patch instanceof com.fasterxml.jackson.databind.node.ObjectNode) || patch.isEmpty()) return false;
                if (q.paramName.isBlank()) return false;
                return applySchemaPatchAcrossAllEndpoints(
                        root, q.paramName, (com.fasterxml.jackson.databind.node.ObjectNode) patch, q.id, lineMap);
            }
        }
    }


    /** 根據 location（"GET /path"）找到對應的 operation 節點 */
    private com.fasterxml.jackson.databind.node.ObjectNode findOperation(
            com.fasterxml.jackson.databind.node.ObjectNode root, String location) {
        Matcher locM = Pattern.compile("(?i)(get|post|put|delete|patch)\\s+(/\\S+)").matcher(location);
        if (!locM.find()) return null;
        String method  = locM.group(1).toLowerCase();
        String apiPath = locM.group(2);

        JsonNode pathsNode = root.get("paths");
        if (pathsNode == null) return null;
        JsonNode pathNode = pathsNode.get(apiPath);
        if (pathNode == null) return null;
        JsonNode opNode = pathNode.get(method);
        if (!(opNode instanceof com.fasterxml.jackson.databind.node.ObjectNode)) return null;
        return (com.fasterxml.jackson.databind.node.ObjectNode) opNode;
    }

    /**
     * v6.0：schemaPatch 已經由 generateBatchPatches() 一次性生成好了，
     * 這裡純粹是「套用」：用 paramName 找出所有 operation 裡同名的參數，
     * 對每一個出現位置各自深拷貝一份 patch 再 merge 進去（因為每個 endpoint
     * 現有的 schema/enum 可能不同，需要各自比對、各自記錄修正細節），
     * 確保跨 endpoint 結果一致。這個方法本身完全不呼叫 LLM。
     */
    private boolean applySchemaPatchAcrossAllEndpoints(com.fasterxml.jackson.databind.node.ObjectNode root,
                                                       String paramName,
                                                       com.fasterxml.jackson.databind.node.ObjectNode schemaPatch,
                                                       String questionId,
                                                       Map<String, Integer> lineMap) {
        List<com.fasterxml.jackson.databind.node.ObjectNode> allParamNodes =
                findAllParametersByName(root, paramName);

        if (allParamNodes.isEmpty()) {
            System.err.printf("[SwaggerRepair] %s 找不到任何名為 %s 的參數%n", questionId, paramName);
            return false;
        }

        int appliedCount = 0;
        for (com.fasterxml.jackson.databind.node.ObjectNode paramNode : allParamNodes) {
            com.fasterxml.jackson.databind.node.ObjectNode schema = getOrCreateSchema(paramNode);
            // 每個 endpoint 各自深拷貝一份 patch，避免互相污染（不同 endpoint 現有的 enum 可能不同）
            com.fasterxml.jackson.databind.node.ObjectNode patchCopy = schemaPatch.deepCopy();
            String logContext = String.format("%s [%s @ %s]", questionId, paramName,
                    findLocationLabel(root, paramNode));
            // 在還沒覆蓋 schema 之前，先反查這個 schema 節點目前在原始檔案裡的 JSON Pointer，
            // 之後每覆蓋一個欄位就能用「schemaPointer + 欄位名」查出原始行號。
            String schemaPointer = findJsonPointer(root, schema);
            mergeSchemaPatch(schema, patchCopy, logContext, lineMap, schemaPointer);
            appliedCount++;
        }

        System.out.printf("[SwaggerRepair] %s：%s 的修正已套用到 %d 個 endpoint%n",
                questionId, paramName, appliedCount);
        return appliedCount > 0;
    }

    /** 給 log 用：嘗試回推這個 parameter 節點屬於哪個 path/method（找不到就回參數名本身） */
    private String findLocationLabel(com.fasterxml.jackson.databind.node.ObjectNode root,
                                     com.fasterxml.jackson.databind.node.ObjectNode paramNode) {
        JsonNode pathsNode = root.get("paths");
        if (pathsNode == null) return "?";
        Iterator<Map.Entry<String, JsonNode>> pathFields = pathsNode.fields();
        while (pathFields.hasNext()) {
            Map.Entry<String, JsonNode> pathEntry = pathFields.next();
            Iterator<Map.Entry<String, JsonNode>> methodFields = pathEntry.getValue().fields();
            while (methodFields.hasNext()) {
                Map.Entry<String, JsonNode> methodEntry = methodFields.next();
                JsonNode params = methodEntry.getValue().get("parameters");
                if (params instanceof com.fasterxml.jackson.databind.node.ArrayNode) {
                    for (JsonNode p : params) {
                        if (p == paramNode) {
                            return methodEntry.getKey().toUpperCase() + " " + pathEntry.getKey();
                        }
                    }
                }
            }
        }
        return "?";
    }

    /** description 修正：純文字，不需要額外 LLM 呼叫，但仍跨所有同名參數套用，並記錄每個 endpoint 的覆蓋前後值 */
    private boolean applyDescriptionAcrossAllEndpoints(com.fasterxml.jackson.databind.node.ObjectNode root,
                                                       String paramName, String description, String questionId,
                                                       Map<String, Integer> lineMap) {
        List<com.fasterxml.jackson.databind.node.ObjectNode> allParamNodes =
                findAllParametersByName(root, paramName);
        if (allParamNodes.isEmpty()) return false;
        for (com.fasterxml.jackson.databind.node.ObjectNode paramNode : allParamNodes) {
            JsonNode old = paramNode.get("description");
            // 反查這個參數節點目前在原始檔案裡的 JSON Pointer，再接上 /description 反查行號
            String paramPointer = findJsonPointer(root, paramNode);
            String descPointer = paramPointer == null ? null : paramPointer + "/description";
            System.out.printf("[SwaggerRepair] %s 覆蓋 %s.description  原值: %s → 新值: \"%s\" %s%n",
                    questionId, paramName, old == null ? "(無)" : old.asText(), description,
                    lineInfo(lineMap, descPointer));
            paramNode.put("description", description);
        }
        System.out.printf("[SwaggerRepair] %s：%s 的 description 已套用到 %d 個 endpoint%n",
                questionId, paramName, allParamNodes.size());
        return true;
    }

    private static final Set<String> HTTP_METHODS =
            Set.of("get", "post", "put", "delete", "patch", "head", "options", "trace");

    /**
     * 在整份 Swagger 的 paths 下，遍歷所有 path × method × parameters，
     * 找出 name 等於 paramName 的所有 parameter 物件節點。
     *
     * 泛化重點：除了 operation（method）層級的 parameters，
     * 也會掃描 path item 層級的共用 parameters
     * （OpenAPI/Swagger 規範允許在 path 層定義對該路徑下所有 method 共用的參數，
     *  很多真實世界的 API 文件 —— 包含路徑參數 —— 會這樣寫，若不掃描這層會找不到該參數）。
     */
    private List<com.fasterxml.jackson.databind.node.ObjectNode> findAllParametersByName(
            com.fasterxml.jackson.databind.node.ObjectNode root, String paramName) {
        List<com.fasterxml.jackson.databind.node.ObjectNode> result = new ArrayList<>();
        JsonNode pathsNode = root.get("paths");
        if (pathsNode == null) return result;

        Iterator<Map.Entry<String, JsonNode>> pathIt = pathsNode.fields();
        while (pathIt.hasNext()) {
            Map.Entry<String, JsonNode> pathEntry = pathIt.next();
            JsonNode pathItem = pathEntry.getValue();
            if (!(pathItem instanceof com.fasterxml.jackson.databind.node.ObjectNode)) continue;

            // path item 層級共用參數
            collectMatchingParams(pathItem.get("parameters"), paramName, result);

            Iterator<Map.Entry<String, JsonNode>> methodIt = pathItem.fields();
            while (methodIt.hasNext()) {
                Map.Entry<String, JsonNode> methodEntry = methodIt.next();
                if (!HTTP_METHODS.contains(methodEntry.getKey())) continue;

                JsonNode opNode = methodEntry.getValue();
                if (!(opNode instanceof com.fasterxml.jackson.databind.node.ObjectNode)) continue;

                // operation（method）層級參數
                collectMatchingParams(opNode.get("parameters"), paramName, result);
            }
        }
        return result;
    }

    /** 從一個 parameters 陣列節點中，找出 name 等於 paramName 的所有 parameter 物件，加進 out */
    private void collectMatchingParams(JsonNode paramsNode, String paramName,
                                       List<com.fasterxml.jackson.databind.node.ObjectNode> out) {
        if (!(paramsNode instanceof com.fasterxml.jackson.databind.node.ArrayNode)) return;
        for (JsonNode p : paramsNode) {
            if (!(p instanceof com.fasterxml.jackson.databind.node.ObjectNode)) continue;
            com.fasterxml.jackson.databind.node.ObjectNode param =
                    (com.fasterxml.jackson.databind.node.ObjectNode) p;
            JsonNode nameNode = param.get("name");
            if (nameNode != null && paramName.equals(nameNode.asText())
                    // 避免同一個 parameter 物件因 path+method 都掃到而被重複加入兩次
                    && out.stream().noneMatch(existing -> existing == param)) {
                out.add(param);
            }
        }
    }

    /**
     * 取得 parameter 的「schema 容器」節點，用來讀寫 type/enum/minimum/maximum/format 等欄位。
     *
     * 泛化重點 —— 相容兩種規範寫法：
     *   - OpenAPI 3.x：欄位包在獨立的 "schema" 子物件裡，例如
     *     { "name":"year", "in":"query", "schema": { "type":"integer", "enum":[...] } }
     *   - Swagger 2.0：非 body 參數沒有 "schema" 子物件，
     *     type/enum/minimum/maximum 等欄位直接寫在參數物件本身，例如
     *     { "name":"year", "in":"query", "type":"integer", "enum":[...] }
     *
     * 若偵測到 Swagger 2.0 風格（已有 "type" 但沒有 "schema"，且 in != "body"），
     * 直接把整個 parameter 物件當作 schema 容器使用；
     * 否則沿用 OpenAPI 3.x 的做法，沒有就新建一個空的 "schema" 子物件。
     */
    private com.fasterxml.jackson.databind.node.ObjectNode getOrCreateSchema(
            com.fasterxml.jackson.databind.node.ObjectNode paramNode) {
        JsonNode schemaNode = paramNode.get("schema");
        if (schemaNode instanceof com.fasterxml.jackson.databind.node.ObjectNode) {
            return (com.fasterxml.jackson.databind.node.ObjectNode) schemaNode;
        }

        JsonNode inNode = paramNode.get("in");
        boolean isSwagger2Style = paramNode.has("type")
                && (inNode == null || !"body".equals(inNode.asText()));
        if (isSwagger2Style) {
            return paramNode; // Swagger 2.0：parameter 物件本身就是 schema 容器
        }

        com.fasterxml.jackson.databind.node.ObjectNode schema = MAPPER.createObjectNode();
        paramNode.set("schema", schema);
        return schema;
    }

    /**
     * 唯讀版本：只是「看」目前的 schema 內容（給 prompt 組上下文用），不會建立新節點、
     * 也不會動到原始資料。同樣相容 OpenAPI 3.x（"schema" 子物件）跟 Swagger 2.0（欄位在本身）。
     */
    private JsonNode peekSchema(com.fasterxml.jackson.databind.node.ObjectNode paramNode) {
        JsonNode schemaNode = paramNode.get("schema");
        if (schemaNode instanceof com.fasterxml.jackson.databind.node.ObjectNode) return schemaNode;
        return paramNode; // Swagger 2.0 風格，或目前還沒有 schema：直接回參數物件本身當預覽
    }

    private static final Random SAMPLE_RNG = new Random();

    /**
     * 把 LLM 生成的 schema patch merge 進現有 schema 節點。
     *
     * v6.0 行為改變（不再刪除資料）：
     *   - 若原本 schema 已有 enum，預設保留；只有當某個 enum 值「真的超出」
     *     有效 minimum/maximum 範圍時，才把那個壞值改成在範圍內隨機取樣的新值，
     *     其餘原本就合法的 enum 值原樣保留，陣列長度不變。
     *   - 有效範圍判斷：patch 有提供 minimum/maximum 就用 patch 的，
     *     否則沿用 schema 原本的 minimum/maximum。
     *   - 通用刪除語意：patch 中某欄位的值若為 JSON null，代表「請從 schema
     *     移除這個欄位」；其餘有實際值的欄位直接覆蓋。
     *   - 每個欄位的「覆蓋前 → 覆蓋後」都會印出 log，logContext 用來標示
     *     是哪一題、哪個參數、哪個 endpoint 的修改。
     */
    private void mergeSchemaPatch(com.fasterxml.jackson.databind.node.ObjectNode schema,
                                  com.fasterxml.jackson.databind.node.ObjectNode patch,
                                  String logContext,
                                  Map<String, Integer> lineMap,
                                  String schemaPointer) {

        // ── 1. min/max 順序防呆（只在 patch 自己提供時才需要修正）──────────────
        boolean patchHasMin = patch.has("minimum") && !patch.get("minimum").isNull() && patch.get("minimum").isNumber();
        boolean patchHasMax = patch.has("maximum") && !patch.get("maximum").isNull() && patch.get("maximum").isNumber();
        if (patchHasMin && patchHasMax) {
            double min = patch.get("minimum").asDouble();
            double max = patch.get("maximum").asDouble();
            if (min > max) {
                patch.put("minimum", max);
                patch.put("maximum", min);
                System.out.printf("[SwaggerRepair] %s minimum/maximum 順序顛倒，自動互換為 [%s, %s]%n",
                        logContext, max, min);
            }
        }

        // ── 2. 算出「有效範圍」：patch 有給就用 patch 的，否則沿用 schema 原本的 ──
        JsonNode minNode = patchHasMin ? patch.get("minimum") : schema.get("minimum");
        JsonNode maxNode = patchHasMax ? patch.get("maximum") : schema.get("maximum");
        boolean hasMin = minNode != null && minNode.isNumber();
        boolean hasMax = maxNode != null && maxNode.isNumber();
        double min = hasMin ? minNode.asDouble() : Double.NEGATIVE_INFINITY;
        double max = hasMax ? maxNode.asDouble() : Double.POSITIVE_INFINITY;

        boolean isInteger = "integer".equals(textOrNull(patch.get("type")))
                || "integer".equals(textOrNull(schema.get("type")));

        // ── 3. 決定要檢查的 enum 來源：patch 有提供新 enum 就檢查新的，
        //       否則檢查 schema 原本就有的 enum（這就是「保留原本 enum，但修掉裡面壞值」）──
        JsonNode enumSource = (patch.has("enum") && patch.get("enum") instanceof com.fasterxml.jackson.databind.node.ArrayNode
                && !patch.get("enum").isNull())
                ? patch.get("enum")
                : schema.get("enum");

        if (enumSource instanceof com.fasterxml.jackson.databind.node.ArrayNode && (hasMin || hasMax)) {
            com.fasterxml.jackson.databind.node.ArrayNode fixed = MAPPER.createArrayNode();
            int fixedCount = 0;
            for (JsonNode v : enumSource) {
                if (v.isNumber()) {
                    double d = v.asDouble();
                    if (d < min || d > max) {
                        JsonNode sampled = sampleInRange(min, max, isInteger);
                        String enumPointer = schemaPointer == null ? null : schemaPointer + "/enum";
                        System.out.printf(
                                "[SwaggerRepair] %s enum 值 %s 超出範圍 [%s, %s]，隨機取樣替換為 %s %s%n",
                                logContext, v, fmt(hasMin, min), fmt(hasMax, max), sampled,
                                lineInfo(lineMap, enumPointer));
                        fixed.add(sampled);
                        fixedCount++;
                    } else {
                        fixed.add(v); // 合法值原樣保留
                    }
                } else {
                    fixed.add(v); // 字串 enum 跟數值範圍語意不同，不做範圍檢查
                }
            }
            if (fixedCount > 0) {
                patch.set("enum", fixed); // 用「保留正確值＋取樣替換壞值」的結果覆蓋 patch，陣列長度不變
                System.out.printf("[SwaggerRepair] %s enum 共 %d/%d 個值被取樣修正，其餘保留%n",
                        logContext, fixedCount, enumSource.size());
            } else if (!patch.has("enum")) {
                // patch 本來沒給新 enum，但 schema 原本的 enum 全部合法 → 不需要動，維持原樣
                patch.set("enum", enumSource);
            }
        }

        // ── 4. 真正寫入 schema，逐欄位記錄覆蓋前後值 ───────────────────────────
        Iterator<Map.Entry<String, JsonNode>> fields = patch.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            JsonNode newValue = entry.getValue();
            JsonNode oldValue = schema.get(key);

            String fieldPointer = schemaPointer == null ? null : schemaPointer + "/" + escapeJsonPointer(key);

            if (newValue == null || newValue.isNull()) {
                if (oldValue != null) {
                    System.out.printf("[SwaggerRepair] %s 移除 .%s  原值: %s %s%n",
                            logContext, key, oldValue, lineInfo(lineMap, fieldPointer));
                }
                schema.remove(key);
                continue;
            }

            if (oldValue == null) {
                System.out.printf("[SwaggerRepair] %s 新增 .%s = %s%n", logContext, key, newValue);
            } else if (!oldValue.equals(newValue)) {
                System.out.printf("[SwaggerRepair] %s 覆蓋 .%s  原值: %s → 新值: %s %s%n",
                        logContext, key, oldValue, newValue, lineInfo(lineMap, fieldPointer));
            }
            schema.set(key, newValue);
        }
    }

    /** 在 [min,max] 範圍內隨機取樣一個值；isInteger 為 true 時回傳整數，否則回傳兩位小數的浮點數 */
    private JsonNode sampleInRange(double min, double max, boolean isInteger) {
        if (Double.isInfinite(min)) min = isInteger ? Integer.MIN_VALUE / 2.0 : -1_000_000.0;
        if (Double.isInfinite(max)) max = isInteger ? Integer.MAX_VALUE / 2.0 : 1_000_000.0;
        double sampled = min + SAMPLE_RNG.nextDouble() * (max - min);
        if (isInteger) {
            return com.fasterxml.jackson.databind.node.IntNode.valueOf((int) Math.round(sampled));
        }
        return com.fasterxml.jackson.databind.node.DoubleNode.valueOf(Math.round(sampled * 100) / 100.0);
    }

    private String textOrNull(JsonNode n) {
        return (n != null && n.isTextual()) ? n.asText() : null;
    }

    private String fmt(boolean has, double v) {
        return has ? String.valueOf(v) : "不限";
    }

    /**
     * 把 generateBatchPatches() 生成的狀態碼 patch 寫回 operation.responses
     * （只新增目前 responses 裡還沒有的碼，不覆蓋已存在的碼，並記錄每個新增的碼）。
     */
    private boolean mergeResponseCodePatch(com.fasterxml.jackson.databind.node.ObjectNode root,
                                           com.fasterxml.jackson.databind.node.ObjectNode operation,
                                           com.fasterxml.jackson.databind.node.ObjectNode patch,
                                           String questionId,
                                           Map<String, Integer> lineMap) {
        if (patch.isEmpty()) return false;

        JsonNode respNode = operation.get("responses");
        com.fasterxml.jackson.databind.node.ObjectNode responses;
        if (respNode instanceof com.fasterxml.jackson.databind.node.ObjectNode) {
            responses = (com.fasterxml.jackson.databind.node.ObjectNode) respNode;
        } else {
            responses = MAPPER.createObjectNode();
            operation.set("responses", responses);
        }
        String responsesPointer = findJsonPointer(root, responses);

        boolean added = false;
        Iterator<Map.Entry<String, JsonNode>> fields = patch.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            if (!responses.has(entry.getKey())) {
                System.out.printf("[SwaggerRepair] %s 新增 responses.%s = %s%n",
                        questionId, entry.getKey(), entry.getValue());
                responses.set(entry.getKey(), entry.getValue());
                added = true;
            } else {
                String existingPointer = responsesPointer == null ? null
                        : responsesPointer + "/" + escapeJsonPointer(entry.getKey());
                System.out.printf("[SwaggerRepair] %s responses.%s 已存在，保留原值，不覆蓋 %s%n",
                        questionId, entry.getKey(), lineInfo(lineMap, existingPointer));
            }
        }
        return added;
    }

    /**
     * 在 responses 物件中補上缺少的狀態碼。
     * value 可能是單一碼（"404"）、多碼（"400,404"）或帶說明（"404: Resource not found"）。
     */
    private boolean patchResponseCode(com.fasterxml.jackson.databind.node.ObjectNode operation, String value) {
        JsonNode respNode = operation.get("responses");
        com.fasterxml.jackson.databind.node.ObjectNode responses;
        if (respNode instanceof com.fasterxml.jackson.databind.node.ObjectNode) {
            responses = (com.fasterxml.jackson.databind.node.ObjectNode) respNode;
        } else {
            responses = MAPPER.createObjectNode();
            operation.set("responses", responses);
        }

        boolean added = false;
        for (String part : value.split(",")) {
            part = part.trim();
            if (part.isEmpty()) continue;
            String code;
            String desc;
            int colonIdx = part.indexOf(':');
            if (colonIdx > 0 && part.substring(0, colonIdx).trim().matches("\\d+")) {
                code = part.substring(0, colonIdx).trim();
                desc = part.substring(colonIdx + 1).trim();
            } else {
                Matcher m = Pattern.compile("(\\d{3})").matcher(part);
                if (!m.find()) continue;
                code = m.group(1);
                desc = "Error " + code;
            }
            if (!responses.has(code)) {
                com.fasterxml.jackson.databind.node.ObjectNode codeNode = MAPPER.createObjectNode();
                codeNode.put("description", desc.isEmpty() ? ("Error " + code) : desc);
                responses.set(code, codeNode);
                added = true;
            }
        }
        return added;
    }

    /**
     * 補上 requestBody，schema 已由 generateBatchPatches() 批次生成好
     * （含 properties/required 等完整內容），這裡純粹套用，不呼叫 LLM。
     */
    private boolean patchRequestBodySchema(com.fasterxml.jackson.databind.node.ObjectNode root,
                                           com.fasterxml.jackson.databind.node.ObjectNode operation,
                                           com.fasterxml.jackson.databind.node.ObjectNode schema,
                                           String questionId,
                                           Map<String, Integer> lineMap) {
        if (operation.has("requestBody")) {
            String opPointer = findJsonPointer(root, operation);
            String rbPointer = opPointer == null ? null : opPointer + "/requestBody";
            System.out.printf("[SwaggerRepair] %s requestBody 已存在，保留原值，不覆蓋 %s%n",
                    questionId, lineInfo(lineMap, rbPointer));
            return false; // 已存在就不覆蓋，避免破壞既有結構
        }
        if (schema == null || schema.isEmpty()) return false;

        com.fasterxml.jackson.databind.node.ObjectNode requestBody = MAPPER.createObjectNode();
        requestBody.put("required", true);
        com.fasterxml.jackson.databind.node.ObjectNode content = MAPPER.createObjectNode();
        com.fasterxml.jackson.databind.node.ObjectNode mediaType = MAPPER.createObjectNode();
        mediaType.set("schema", schema);
        content.set("application/json", mediaType);
        requestBody.set("content", content);
        operation.set("requestBody", requestBody);
        System.out.printf("[SwaggerRepair] %s 新增 requestBody.content.application/json.schema = %s%n",
                questionId, schema);
        return true;
    }

    // ════════════════════════════════════════════════════════════════════════
    // YAML fallback（字串式 patch，僅在 Swagger 為 YAML 格式時使用）
    // ════════════════════════════════════════════════════════════════════════

    private String applyAnswersYamlFallback(String swagger,
                                            List<RepairQuestion> questions,
                                            Map<String, String> answers) {
        String current = swagger;
        Set<String> originalPaths = extractAllPaths(swagger);
        int patched = 0;

        for (RepairQuestion q : questions) {
            String selected = answers.getOrDefault(q.id, "skipThisIssue").trim();
            if ("skipThisIssue".equals(selected) || selected.isEmpty()) continue;

            String fragment = resolveValueToApply(q, selected);
            if (fragment == null || fragment.isBlank()) continue;
            if (!looksLikeYaml(fragment)) {
                fragment = callLlmForFragment(current, q.location, fragment);
            }
            if (fragment == null || fragment.isBlank()) continue;

            String candidate = patchYamlFragment(current, q.location, fragment);
            if (pathsIntact(candidate, originalPaths)) {
                current = candidate;
                patched++;
                System.out.printf("[SwaggerRepair] patch %s (%s)%n", q.id, q.location);
            } else {
                System.err.printf("[SwaggerRepair] %s patch 損壞路徑，已丟棄%n", q.id);
            }
        }

        System.out.printf("[SwaggerRepair] applyAnswers (YAML) 完成：%d/%d patch 成功%n",
                patched, questions.size());
        return current;
    }

    // ════════════════════════════════════════════════════════════════════════
    // patchYamlFragment（YAML fallback 專用，JSON 已改用 Jackson tree）
    // ════════════════════════════════════════════════════════════════════════

    private String patchYamlFragment(String swaggerContent, String location, String fragment) {
        if (fragment == null || fragment.isBlank()) return swaggerContent;
        if (swaggerContent == null || swaggerContent.isBlank()) return swaggerContent;

        Matcher locM = Pattern.compile("(?i)(get|post|put|delete|patch)\\s+(/\\S+)")
                .matcher(location);
        if (!locM.find()) {
            return swaggerContent + "\n" + fragment;
        }

        String method  = locM.group(1).toLowerCase();
        String apiPath = locM.group(2);
        boolean isJson = swaggerContent.trim().startsWith("{");

        if (isJson) {
            // JSON 已改由 applyAnswers() 的 Jackson tree 邏輯處理，
            // 不應該走到這裡；保險起見直接回退原文，避免呼叫已移除的字串式 JSON patch。
            System.err.println("[SwaggerRepair] patchYamlFragment 收到 JSON 內容，這不應發生，回退原文");
            return swaggerContent;
        }
        return patchYaml(swaggerContent, method, apiPath, location, fragment);
    }

    private String patchYaml(String yaml, String method, String apiPath,
                             String location, String fragment) {
        String[] lines = yaml.split("\n", -1);
        StringBuilder sb = new StringBuilder();
        String subTarget = extractSubTarget(location);

        boolean inPath   = false;
        boolean inMethod = false;
        boolean inserted = false;
        int methodIndent = -1;

        for (String line : lines) {
            String stripped = line.stripLeading();
            int indent = line.length() - stripped.length();

            if (!inPath && (stripped.startsWith("\"" + apiPath + "\"")
                    || stripped.startsWith(apiPath + ":"))) {
                inPath = true;
            }

            if (inPath && !inMethod && stripped.startsWith(method + ":")) {
                inMethod = true;
                methodIndent = indent;
                sb.append(line).append("\n");
                continue;
            }

            if (inMethod && !inserted) {
                if (!stripped.isEmpty() && indent <= methodIndent) {
                    appendFragmentLines(sb, fragment, methodIndent + 2);
                    inserted = true;
                    inMethod = false;
                    inPath   = false;
                }
                if (!inserted && !subTarget.isEmpty() && stripped.startsWith(subTarget + ":")) {
                    sb.append(line).append("\n");
                    appendFragmentLines(sb, fragment, indent + 2);
                    inserted = true;
                    continue;
                }
            }
            sb.append(line).append("\n");
        }

        if (!inserted) {
            appendFragmentLines(sb, fragment, (methodIndent >= 0 ? methodIndent + 2 : 4));
        }
        return sb.toString();
    }

    private void appendFragmentLines(StringBuilder sb, String fragment, int baseIndent) {
        String[] fragmentLines = fragment.split("\n", -1);
        int minIndent = Integer.MAX_VALUE;
        for (String fl : fragmentLines) {
            if (!fl.isBlank()) {
                int ind = fl.length() - fl.stripLeading().length();
                if (ind < minIndent) minIndent = ind;
            }
        }
        if (minIndent == Integer.MAX_VALUE) minIndent = 0;
        for (String fl : fragmentLines) {
            if (!fl.isBlank()) {
                int orig = fl.length() - fl.stripLeading().length();
                int newInd = baseIndent + (orig - minIndent);
                sb.append(" ".repeat(Math.max(0, newInd)))
                        .append(fl.stripLeading()).append("\n");
            }
        }
    }

    private String extractSubTarget(String location) {
        if (location.contains("response"))   return "responses";
        if (location.contains("parameter"))  return "parameters";
        if (location.contains("requestBody") || location.contains("request")) return "requestBody";
        return "";
    }

    // ════════════════════════════════════════════════════════════════════════
    // Utility
    // ════════════════════════════════════════════════════════════════════════

    private Set<String> extractAllPaths(String swagger) {
        Set<String> paths = new HashSet<>();
        Matcher m = Pattern.compile("\"(/[^\"\\s]+)\"\\s*:").matcher(swagger);
        while (m.find()) { String p = m.group(1); if (p.contains("/")) paths.add(p); }
        Matcher my = Pattern.compile("^\\s+(/[^\\s:]+)\\s*:", Pattern.MULTILINE).matcher(swagger);
        while (my.find()) { String p = my.group(1); if (p.startsWith("/")) paths.add(p); }
        return paths;
    }

    private boolean pathsIntact(String candidate, Set<String> originalPaths) {
        for (String path : originalPaths) {
            if (!candidate.contains(path)) return false;
        }
        return true;
    }

    private boolean looksLikeYaml(String s) {
        if (s == null || s.isBlank()) return false;
        return s.contains(":") && (s.contains("\n") || s.trim().matches("'?\\d+'?\\s*:.*"));
    }

    private String callLlmForFragment(String swagger, String location, String userInput) {
        String context = extractPathContext(swagger, location, 1500);
        String prompt = """
你是 Swagger 補強助理。根據使用者說明，生成最小 YAML 片段修正指定位置。
只輸出 YAML 片段，不要輸出整個 Swagger，不要 markdown code fence。
❌ 禁止修改任何 API 路徑 key
✅ 只補充 description、example、enum、responses 等欄位內容

位置: """ + location + """

使用者說明: """ + userInput + """

相關 Swagger 片段：
""" + context + """

請輸出最小 YAML 片段：
""";
        try {
            String raw = callLlm(prompt);
            if (raw.startsWith("```")) {
                raw = raw.replaceAll("^```[a-z]*\n?", "").replaceAll("```$", "").trim();
            }
            return raw;
        } catch (Exception e) {
            System.err.println("[SwaggerRepair] callLlmForFragment 失敗: " + e.getMessage());
            return "";
        }
    }

    private String extractPathContext(String swagger, String location, int maxChars) {
        String pathPart = location.replaceAll("(?i)^(get|post|put|delete|patch)\\s+", "")
                .replaceAll("\\s*>.*", "").trim();
        if (pathPart.isEmpty()) return "";
        int idx = swagger.indexOf("\"" + pathPart + "\"");
        if (idx < 0) idx = swagger.indexOf(pathPart + ":");
        if (idx < 0) return swagger.substring(0, Math.min(1000, swagger.length()));
        int start = Math.max(0, idx - 50);
        int end   = Math.min(swagger.length(), idx + maxChars);
        return swagger.substring(start, end);
    }

    private String callLlm(String prompt) {
        try {
            return chatModel.call(new Prompt(prompt))
                    .getResult().getOutput().getText();
        } catch (Exception e) {
            System.err.println("[SwaggerRepair] LLM 呼叫失敗: " + e.getMessage());
            return "";
        }
    }
}