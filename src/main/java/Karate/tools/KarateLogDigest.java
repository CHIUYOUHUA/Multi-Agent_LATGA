package Karate.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把一次 Karate 執行的結果整理成修復 Agent 看得懂的摘要。
 *
 * 資料來源是 KarateExecutor 的逐列紀錄（ScenarioRecord），不是去解析主控台文字，所以每個欄位都是確定的。
 * 整理的內容：
 *   1. 分類：每個失敗歸到一個 Category，環境問題標成「不用修」
 *   2. 合併：同一個 Scenario、同一個原因的多個 Examples 列合併成一組，只列出值
 *   3. 清理：去掉堆疊、ANSI 色碼、暫存路徑、時間戳、Karate 的 >>>> 標記；response 截短，HTML 只留長度
 *
 * 用法：toPromptText(上限) 給 LLM；toJson() 給程式；saveTo(資料夾, runId) 留底。
 */
public final class KarateLogDigest {

    public enum Category {
        /** 實際狀態碼不在斷言清單裡 */
        STATUS_MISMATCH(true),
        /** 狀態碼沒問題，但其他 match 失敗 */
        BODY_ASSERTION(true),
        /** 腳本本身寫錯（ReferenceError、SyntaxError） */
        SCRIPT_ERROR(true),
        /** 整份 feature 解析失敗，一個請求都沒送 */
        PARSE_ERROR(true),
        /** 逾時，環境問題 */
        ENV_TIMEOUT(false),
        /** 連線失敗，環境問題 */
        ENV_NETWORK(false),
        /** 沒有執行（時間用完或 method 被限制） */
        SKIPPED(false),
        OTHER(true);

        public final boolean repairable;
        Category(boolean repairable) { this.repairable = repairable; }
    }

    /** 同一原因的一組失敗。 */
    public static final class Group {
        public final Category category;
        public final String scenario;
        public final int line;
        public final String method;
        public final String url;
        public final Integer actualStatus;
        public final List<Integer> assertedStatus;
        public final String failedStep;
        public final String message;
        public final String response;
        public final String hint;
        /** 這組包含的 Examples 列（一般 Scenario 是空的） */
        public final List<Map<String, String>> rows = new ArrayList<>();
        int count;

        Group(Category category, String scenario, int line, String method, String url, Integer actualStatus,
              List<Integer> assertedStatus, String failedStep, String message, String response, String hint) {
            this.category = category;
            this.scenario = scenario;
            this.line = line;
            this.method = method;
            this.url = url;
            this.actualStatus = actualStatus;
            this.assertedStatus = assertedStatus;
            this.failedStep = failedStep;
            this.message = message;
            this.response = response;
            this.hint = hint;
        }

        public int count() { return count; }
    }

    private static final int MAX_RESPONSE_CHARS = 300;
    private static final int MAX_MESSAGE_LINES = 8;
    private static final int MAX_ROWS_SHOWN = 5;
    private static final AtomicInteger SAVE_SEQ = new AtomicInteger();
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private final int total, passed, failed, skipped;
    private final long millis;
    private final boolean timedOut;
    private final List<Group> groups;

    private KarateLogDigest(int total, int passed, int failed, int skipped, long millis,
                            boolean timedOut, List<Group> groups) {
        this.total = total;
        this.passed = passed;
        this.failed = failed;
        this.skipped = skipped;
        this.millis = millis;
        this.timedOut = timedOut;
        this.groups = groups;
    }

    public List<Group> groups() { return groups; }
    public int total()          { return total; }
    public int passed()         { return passed; }
    public int failed()         { return failed; }
    public int skipped()        { return skipped; }

    public boolean hasRepairable() {
        return groups.stream().anyMatch(g -> g.category.repairable);
    }

    // ════════════════════════════════════════════════════════════════════════
    // 建立
    // ════════════════════════════════════════════════════════════════════════

    public static KarateLogDigest from(KarateExecutor.ExecutionResult exec) {
        Map<String, Group> grouped = new LinkedHashMap<>();
        int passed = 0, failed = 0, skipped = 0;

        for (KarateExecutor.ScenarioRecord r : exec.getScenarioRecords()) {
            if (r.isSkipped()) {
                skipped++;
                add(grouped, Category.SKIPPED, r, r.getErrorType());
                continue;
            }
            if (r.isPassed()) { passed++; continue; }
            failed++;
            Category category = categorize(r);
            // 狀態碼不符時，實際值和斷言已經有獨立欄位，Karate 的 match 訊息只是重複同樣的內容
            String message = category == Category.STATUS_MISMATCH ? "" : cleanMessage(r.getErrorMessage());
            add(grouped, category, r, message);
        }

        // 沒有任何逐列紀錄卻有語法錯誤：feature 解析失敗
        if (exec.getScenarioRecords().isEmpty() && !exec.isSyntaxValid() && !exec.isTimedOut()) {
            for (String e : exec.getSyntaxErrors()) {
                String msg = cleanMessage(e);
                grouped.computeIfAbsent("PARSE|" + msg, k -> new Group(Category.PARSE_ERROR, "(整份 feature)",
                        lineOf(msg), null, null, null, List.of(), null, msg, null, hintFor(Category.PARSE_ERROR, msg)))
                        .count++;
            }
        }

        // 可修的排前面
        List<Group> groups = new ArrayList<>(grouped.values());
        groups.sort((a, b) -> Boolean.compare(b.category.repairable, a.category.repairable));
        int total = exec.getScenarioRecords().size();
        return new KarateLogDigest(total, passed, failed, skipped,
                exec.getExecutionTimeMillis(), exec.isTimedOut(), groups);
    }

    private static void add(Map<String, Group> grouped, Category category,
                            KarateExecutor.ScenarioRecord r, String message) {
        KarateExecutor.HttpCallRecord last = lastCall(r);
        Integer actual = r.getActualStatus();
        // 不把行號放進 key：Outline 每一列的行號都不同，放了就合併不起來
        String key = category + "|" + r.getName() + "|" + actual + "|" + normalizeForGrouping(message);
        Group g = grouped.get(key);
        if (g == null) {
            g = new Group(category, r.getName(), r.getLine(),
                    last != null ? last.getMethod() : r.getDeclaredMethod(),
                    last != null ? last.getUrl() : null,
                    actual, r.getAssertedStatusCodes(), r.getFailedStep(), message,
                    last != null ? cleanResponse(last) : null,
                    hintFor(category, message));
            grouped.put(key, g);
        }
        g.count++;
        if (!r.getExampleData().isEmpty()) {
            Map<String, String> row = new LinkedHashMap<>();
            r.getExampleData().forEach((k, v) -> row.put(k, String.valueOf(v)));
            g.rows.add(row);
        }
    }

    private static KarateExecutor.HttpCallRecord lastCall(KarateExecutor.ScenarioRecord r) {
        List<KarateExecutor.HttpCallRecord> calls = r.getCalls();
        return calls.isEmpty() ? null : calls.get(calls.size() - 1);
    }

    static Category categorize(KarateExecutor.ScenarioRecord r) {
        String type = r.getErrorType();
        if ("SCRIPT_ERROR".equals(type)) return Category.SCRIPT_ERROR;
        if ("TIMEOUT".equals(type)) return Category.ENV_TIMEOUT;
        if ("HTTP".equals(type)) return Category.ENV_NETWORK;
        if ("ASSERTION".equals(type)) {
            Boolean inSet = r.isStatusInAssertedSet();
            return Boolean.FALSE.equals(inSet) ? Category.STATUS_MISMATCH : Category.BODY_ASSERTION;
        }
        return Category.OTHER;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 清理
    // ════════════════════════════════════════════════════════════════════════

    private static final Pattern ANSI = Pattern.compile("\u001B\\[[;\\d]*[A-Za-z]");
    private static final Pattern LOG_PREFIX =
            Pattern.compile("^\\d{2}:\\d{2}:\\d{2}\\.\\d{3}\\s+(\\[[^\\]]*\\]\\s+)?(TRACE|DEBUG|INFO|WARN|ERROR)\\s+\\S+\\s+-\\s+");
    private static final Pattern STACK_LINE =
            Pattern.compile("^\\s*(at\\s+[\\w.$<>]+\\(.*\\)|\\.\\.\\.\\s*\\d+\\s+more|Caused by:.*)\\s*$");
    private static final Pattern FEATURE_PATH =
            Pattern.compile("(?:[A-Za-z]:)?[\\\\/\\w .\\-()]*[\\\\/](?:classpath:)?([\\w.\\-]+\\.feature)");
    /** 標記線、JS 引擎的呼叫位置、Karate 逐元素比對清單的內容（$[3] | not equal ...）。 */
    private static final Pattern NOISE_LINE =
            Pattern.compile("^\\s*(>{3,}.*|<{3,}.*|-{3,}|={3,}|file:.*|classpath:.*|- <js>.*|\\$\\[\\d+].*)\\s*$");
    /** digest.feature:22 這種位置：行號含 KarateExecutor 注入的 Background，和原始腳本對不上。 */
    private static final Pattern FEATURE_LOCATION = Pattern.compile("^\\s*[\\w.\\-]+\\.feature:\\d+\\s*$");
    private static final Pattern POLYGLOT_PREFIX =
            Pattern.compile("(org\\.graalvm\\.polyglot\\.PolyglotException|java\\.lang\\.\\w+(Exception|Error)|com\\.intuit\\.karate\\.\\S*Exception):\\s*");

    /** 把 Karate / JVM 的錯誤訊息整理成幾行重點。 */
    public static String cleanMessage(String raw) {
        if (raw == null) return "";
        String s = ANSI.matcher(raw).replaceAll("");
        Set<String> kept = new LinkedHashSet<>();     // 去掉重複的行（Karate 常把同一句印兩次）
        for (String line : s.split("\\R")) {
            String t = LOG_PREFIX.matcher(line).replaceFirst("");
            if (t.isBlank() || STACK_LINE.matcher(t).matches() || NOISE_LINE.matcher(t).matches()) continue;
            t = POLYGLOT_PREFIX.matcher(t).replaceAll("");
            t = FEATURE_PATH.matcher(t).replaceAll("$1").trim();
            if (FEATURE_LOCATION.matcher(t).matches()) continue;
            if (!t.isEmpty()) kept.add(t);
            if (kept.size() >= MAX_MESSAGE_LINES) break;
        }
        return String.join("\n", kept);
    }

    /** 分組時把會隨著每一列改變的內容（值、長度、耗時）拿掉，同一原因才合得起來。 */
    private static String normalizeForGrouping(String message) {
        if (message == null) return "";
        return message.replaceAll("'[^']*'", "'_'").replaceAll("\"[^\"]*\"", "\"_\"").replaceAll("\\d+", "N");
    }

    static String cleanResponse(KarateExecutor.HttpCallRecord c) {
        if (c.isBinary()) return "(binary " + c.getResponseBytes() + " bytes)";
        String body = c.getResponseBody();
        if (body == null || body.isBlank()) return "(empty)";
        String t = body.trim();
        String lower = t.toLowerCase();
        if (lower.startsWith("<!doctype") || lower.startsWith("<html"))
            return "(html " + c.getResponseBytes() + " bytes)";
        t = t.replaceAll("\\s*\\R\\s*", " ");
        return t.length() <= MAX_RESPONSE_CHARS ? t : t.substring(0, MAX_RESPONSE_CHARS) + "...(截短)";
    }

    private static final Pattern NOT_DEFINED = Pattern.compile("\"?([A-Za-z_$][\\w$]*)\"?\\s+is not defined");
    private static final Pattern LINE_NO = Pattern.compile("(?:line\\s+|\\.feature:)(\\d+)");

    private static int lineOf(String message) {
        Matcher m = LINE_NO.matcher(message);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    private static String hintFor(Category category, String message) {
        switch (category) {
            case SCRIPT_ERROR: {
                Matcher m = NOT_DEFINED.matcher(message == null ? "" : message);
                if (m.find())
                    return "變數 " + m.group(1) + " 沒有定義：字串值要加單引號，或確認 Examples 有這一欄";
                return "腳本語法錯誤，只修這個 Scenario 的語法";
            }
            case PARSE_ERROR:
                return "整份 feature 無法解析，先修語法，否則任何請求都不會送出";
            case STATUS_MISMATCH:
                return "依實際狀態碼判斷：是斷言類別錯，還是測試值不符合預期";
            case BODY_ASSERTION:
                return "狀態碼正確，檢查這一步的 match 是否符合實際 response";
            case ENV_TIMEOUT:
            case ENV_NETWORK:
                return "環境問題，不要改腳本";
            default:
                return "";
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 輸出
    // ════════════════════════════════════════════════════════════════════════

    public String summaryLine() {
        Map<Category, Integer> byCategory = new LinkedHashMap<>();
        for (Group g : groups) byCategory.merge(g.category, g.count, Integer::sum);
        return "共 " + total + " 列：通過 " + passed + " / 失敗 " + failed + " / 略過 " + skipped
                + "（" + millis + " ms）" + (timedOut ? " [逾時，只有部分結果]" : "")
                + (byCategory.isEmpty() ? "" : " " + byCategory);
    }

    /** 給 LLM 的文字；超過 maxChars 時，後面的組只留一行摘要（可修的排在前面，不會被先截掉）。 */
    public String toPromptText(int maxChars) {
        StringBuilder sb = new StringBuilder(summaryLine()).append('\n');
        int shown = 0;
        for (Group g : groups) {
            String text = groupText(g);
            if (sb.length() + text.length() > maxChars) break;
            sb.append(text);
            shown++;
        }
        if (shown < groups.size()) {
            sb.append("\n另有 ").append(groups.size() - shown).append(" 組未列出：");
            for (Group g : groups.subList(shown, groups.size())) {
                String brief = "\n- [" + g.category + "] " + g.scenario + " x" + g.count;
                if (sb.length() + brief.length() > maxChars) { sb.append("\n..."); break; }
                sb.append(brief);
            }
        }
        return sb.toString();
    }

    private static String groupText(Group g) {
        StringBuilder sb = new StringBuilder();
        sb.append("\n[").append(g.category).append("] ").append(g.scenario);
        if (g.line > 0) sb.append(" (line ").append(g.line).append(")");
        if (g.count > 1) sb.append(" x").append(g.count);
        sb.append('\n');
        if (g.url != null) sb.append("  請求: ").append(g.method).append(' ').append(g.url).append('\n');
        if (g.actualStatus != null)
            sb.append("  狀態碼: 實際 ").append(g.actualStatus).append("，斷言 ").append(g.assertedStatus).append('\n');
        if (!g.rows.isEmpty()) {
            sb.append("  Examples 列: ");
            List<Map<String, String>> head = g.rows.subList(0, Math.min(MAX_ROWS_SHOWN, g.rows.size()));
            sb.append(head);
            if (g.rows.size() > MAX_ROWS_SHOWN) sb.append(" ...共 ").append(g.rows.size()).append(" 列");
            sb.append('\n');
        }
        if (g.failedStep != null) sb.append("  失敗步驟: ").append(g.failedStep).append('\n');
        if (g.message != null && !g.message.isBlank())
            sb.append("  訊息: ").append(g.message.replace("\n", "\n        ")).append('\n');
        if (g.response != null) sb.append("  回應: ").append(g.response).append('\n');
        if (g.hint != null && !g.hint.isBlank()) sb.append("  建議: ").append(g.hint).append('\n');
        return sb.toString();
    }

    public String toJson() {
        ObjectNode root = JSON.createObjectNode();
        root.put("total", total).put("passed", passed).put("failed", failed)
                .put("skipped", skipped).put("millis", millis).put("timedOut", timedOut);
        ArrayNode list = root.putArray("groups");
        for (Group g : groups) {
            ObjectNode n = list.addObject();
            n.put("category", g.category.name()).put("repairable", g.category.repairable)
                    .put("scenario", g.scenario).put("line", g.line).put("count", g.count)
                    .put("method", g.method).put("url", g.url).put("failedStep", g.failedStep)
                    .put("message", g.message).put("response", g.response).put("hint", g.hint);
            if (g.actualStatus != null) n.put("actualStatus", g.actualStatus);
            ArrayNode asserted = n.putArray("assertedStatus");
            g.assertedStatus.forEach(asserted::add);
            n.set("rows", JSON.valueToTree(g.rows));
        }
        try {
            return JSON.writeValueAsString(root);
        } catch (Exception e) {
            return "{}";
        }
    }

    /** 寫出 .txt（人和 LLM 看）與 .json（程式讀）。寫檔失敗只印警告，不影響流程。 */
    public void saveTo(Path dir, String runId) {
        try {
            Files.createDirectories(dir);
            String base = runId + "_" + String.format("%03d", SAVE_SEQ.incrementAndGet());
            Files.writeString(dir.resolve(base + ".txt"), toPromptText(Integer.MAX_VALUE), StandardCharsets.UTF_8);
            Files.writeString(dir.resolve(base + ".json"), toJson(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            System.out.println("         [Karate] 無法寫出 log 摘要: " + e.getMessage());
        }
    }
}
