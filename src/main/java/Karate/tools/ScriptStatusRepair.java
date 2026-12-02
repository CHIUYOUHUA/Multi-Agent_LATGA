package Karate.tools;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 真實測試之後，能用程式修的先用程式修（修不了的記錄下來才交給 LLM）。
 *
 * 程式能修的：param / header 的字串值沒加引號（ReferenceError）→ 補引號
 *
 * 狀態碼和斷言不符不修：預期來自 Swagger 和參數規則表，和實際不同就是測試找到的問題，
 * 依實際回應改斷言的話，API 的錯誤就找不到了。這些都記錄下來回報。
 *
 * 不改、只記錄的：
 *   401 / 403 / 429                      → 環境問題
 *   正向的 DELETE 回 404、正向的 POST 回 409 → 是資料狀態造成的（前一次測試刪掉或建立過），
 *                                         不是斷言錯，改了下一次就又錯
 */
public final class ScriptStatusRepair {

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private ScriptStatusRepair() {}

    public static final class Result {
        public final String content;
        public final int scriptFixes;
        public final List<String> apiNotes;
        public final List<String> unresolved;

        Result(String content, int scriptFixes, List<String> apiNotes, List<String> unresolved) {
            this.content = content;
            this.scriptFixes = scriptFixes;
            this.apiNotes = apiNotes;
            this.unresolved = unresolved;
        }

        public boolean changed() { return scriptFixes > 0; }
    }

    private static final Pattern SCENARIO =
            Pattern.compile("^(\\s*)Scenario(\\s+Outline)?\\s*:\\s*(.*)$");
    private static final Pattern NOT_DEFINED = Pattern.compile("\"?([A-Za-z_$][\\w$\\-]*)\"?\\s+is not defined");

    /** 409 Conflict：請求本身可以接受，但和目前的資料狀態衝突 */
    public static final int CONFLICT = 409;

    /** 預期接受卻回 409，而且 Swagger 有宣告這個端點會回 409：是資料狀態，不是 API 的錯。預期不變，測試保留。 */
    public static boolean isDataState(KarateExecutor.ScenarioRecord r, SwaggerSpec spec) {
        // 沒有收到回應就失敗的 Scenario 狀態碼是 null，不是資料狀態
        if (spec == null || r.isPassed() || !Integer.valueOf(CONFLICT).equals(r.getActualStatus()) || r.getCalls().isEmpty()) return false;
        if (r.getAssertedStatusCodes().stream().noneMatch(c -> c >= 200 && c < 300)) return false;
        KarateExecutor.HttpCallRecord last = r.getCalls().get(r.getCalls().size() - 1);
        try {
            return spec.declaresStatus(spec.matchEndpoint(last.getMethod(), java.net.URI.create(last.getUrl()).getPath()), CONFLICT);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public static Result repair(String content, List<KarateExecutor.ScenarioRecord> records) {
        return repair(content, records, null);
    }

    public static Result repair(String content, List<KarateExecutor.ScenarioRecord> records, SwaggerSpec spec) {
        List<String> lines = new ArrayList<>(List.of(content.split("\r?\n", -1)));
        List<String> apiNotes = new ArrayList<>(), unresolved = new ArrayList<>();
        int scriptFixes = 0;
        for (KarateExecutor.ScenarioRecord r : records) {
            if (r.isSkipped()) continue;
            if ("SCRIPT_ERROR".equals(r.getErrorType())) {
                if (quoteBareWord(lines, r)) scriptFixes++;
                continue;
            }
            if (!Boolean.FALSE.equals(r.isStatusInAssertedSet())) continue;
            int actual = r.getActualStatus();
            if (isDataState(r, spec)) {
                unresolved.add(r.getName() + " " + r.getExampleData() + "：資料狀態，API 回 409，Swagger 有宣告這個狀態碼，不算 API 錯誤");
                continue;
            }
            String skip = whyNotRepairable(r, actual);
            if (skip == null) skip = finding(r, actual);
            String note = apiNote(r);
            if (note != null) apiNotes.add(r.getName() + "：" + note);
            unresolved.add(r.getName() + " " + r.getExampleData() + "：" + skip);
        }
        return new Result(String.join("\n", lines), scriptFixes, apiNotes, unresolved);
    }

    /** 狀態碼和預期不同是測試的結果，不是腳本的錯，不能改斷言把它蓋掉。 */
    private static String finding(KarateExecutor.ScenarioRecord r, int actual) {
        boolean expectedOk = r.getAssertedStatusCodes().stream().anyMatch(c -> c >= 200 && c < 300);
        if (actual >= 500) return "API 回 " + actual + "（不改斷言）";
        return (expectedOk ? "預期接受，API 卻回 " : "預期拒絕，API 卻回 ") + actual + "（不改斷言）";
    }

    private static String whyNotRepairable(KarateExecutor.ScenarioRecord r, int actual) {
        if (actual == 401 || actual == 403 || actual == 407) return "需要認證（" + actual + "）";
        if (actual == 429) return "被限流（429）";
        if (StatusSets.matchForStatus(actual) == null) return "回應 " + actual + " 無法歸類";
        boolean assertedPositive = r.getAssertedStatusCodes().stream().anyMatch(c -> c >= 200 && c < 300);
        if (assertedPositive && actual == 404 && "DELETE".equals(r.getDeclaredMethod()))
            return "DELETE 回 404，可能是資源已被刪除或不存在，需要測試前先建立資源";
        if (assertedPositive && actual == 409 && "POST".equals(r.getDeclaredMethod()))
            return "POST 回 409，和目前的資料衝突（例如已存在、數量不足），不是斷言錯，要看回應內容";
        return null;
    }

    /** 預期被拒絕卻成功、或收到 5xx：可能是 API 的問題，要留下標記，不是單純改斷言。 */
    private static String apiNote(KarateExecutor.ScenarioRecord r) {
        boolean assertedNegative = r.getAssertedStatusCodes().stream().allMatch(c -> c >= 400);
        int actual = r.getActualStatus();
        if (actual >= 500) return "API_BUG: API 回 " + actual;
        if (assertedNegative && actual < 300) return "API_SUSPECT: 預期被拒絕，但 API 回 " + actual;
        return null;
    }

    private static boolean quoteBareWord(List<String> lines, KarateExecutor.ScenarioRecord r) {
        Matcher m = NOT_DEFINED.matcher(r.getErrorMessage() == null ? "" : r.getErrorMessage());
        if (!m.find() || r.getFailedStep() == null) return false;
        String word = m.group(1);
        Pattern bare = Pattern.compile("^(.*\\b(?:param|header)\\s+[\\w\\-]+\\s*=\\s*)" + Pattern.quote(word) + "\\s*$");
        int start = findScenario(lines, r.getName());
        if (start < 0) return false;
        for (int i = start + 1; i < lines.size() && !isBlockBreak(lines.get(i)); i++) {
            Matcher b = bare.matcher(lines.get(i));
            if (b.matches()) {
                lines.set(i, b.group(1) + "'" + word + "'");
                return true;
            }
        }
        return false;
    }

    // ── 工具 ───────────────────────────────────────────────────────────────

    private static int findScenario(List<String> lines, String name) {
        for (int i = 0; i < lines.size(); i++) {
            Matcher m = SCENARIO.matcher(lines.get(i));
            if (m.matches() && m.group(3).trim().equals(name)) return i;
        }
        return -1;
    }

    private static boolean isBlockBreak(String line) {
        return SCENARIO.matcher(line).matches();
    }
}
