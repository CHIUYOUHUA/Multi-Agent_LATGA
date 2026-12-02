package Karate.tools;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * A 線出口的確定性修復：LLM 有時會把「有 Examples 的 Scenario」寫成 `Scenario:`，
 * 而不是 `Scenario Outline:`。Karate 的語法不允許這樣，整份腳本會解析失敗
 * （錯誤訊息：mismatched input 'Examples:' expecting {SCENARIO, SCENARIO_OUTLINE ...}）。
 *
 * 做法：只要一個 `Scenario:` 區塊裡有 `Examples:`，就把標題關鍵字改成 `Scenario Outline:`。
 * 純字串處理，不呼叫 LLM，其他內容一個字都不動。
 */
public final class FeatureNormalizer {

    private FeatureNormalizer() {}

    public static final class Result {
        public final String content;
        public final int promoted;
        /** 被升級的 Scenario 標題（日誌用） */
        public final List<String> names;

        Result(String content, int promoted, List<String> names) {
            this.content = content;
            this.promoted = promoted;
            this.names = names;
        }
    }

    private static final int CI = Pattern.CASE_INSENSITIVE;
    /** 一般的 `Scenario:`（不含 Outline / Template） */
    private static final Pattern PLAIN_SCENARIO =
            Pattern.compile("^(\\s*)Scenario\\s*:(.*)$", CI);
    /** 區塊邊界：下一個 Scenario（任何種類）、Feature、Background、Rule */
    private static final Pattern BLOCK_BREAK =
            Pattern.compile("^\\s*(Scenario(\\s+Outline|\\s+Template)?|Feature|Background|Rule)\\s*:.*", CI);
    private static final Pattern EXAMPLES =
            Pattern.compile("^\\s*(Examples|Scenarios)\\s*:.*", CI);
    private static final Pattern ANY_SCENARIO =
            Pattern.compile("^(\\s*Scenario(?:\\s+Outline|\\s+Template)?\\s*:\\s*)(.+)$", CI);

    /**
     * Scenario 名稱重複時補上「 (2)」「 (3)」。
     * 修復工具與探測結果都用名稱當 key，同名的 Scenario 會互相覆蓋。
     */
    public static Result uniquifyScenarioNames(String content) {
        if (content == null || content.isEmpty()) return new Result(content, 0, List.of());

        String eol = content.contains("\r\n") ? "\r\n" : "\n";
        String[] lines = content.split("\r?\n", -1);
        java.util.Map<String, Integer> seen = new java.util.HashMap<>();
        List<String> names = new ArrayList<>();

        for (int i = 0; i < lines.length; i++) {
            java.util.regex.Matcher m = ANY_SCENARIO.matcher(lines[i]);
            if (!m.matches()) continue;
            String name = m.group(2).trim();
            int n = seen.merge(name, 1, Integer::sum);
            if (n > 1) {
                lines[i] = m.group(1) + name + " (" + n + ")";
                names.add(name);
            }
        }
        return new Result(String.join(eol, lines), names.size(), names);
    }

    public static Result promoteScenariosWithExamples(String content) {
        if (content == null || content.isEmpty()) return new Result(content, 0, List.of());

        String eol = content.contains("\r\n") ? "\r\n" : "\n";
        String[] lines = content.split("\r?\n", -1);
        List<String> names = new ArrayList<>();

        for (int i = 0; i < lines.length; i++) {
            java.util.regex.Matcher m = PLAIN_SCENARIO.matcher(lines[i]);
            if (!m.matches()) continue;

            int end = i + 1;
            while (end < lines.length && !BLOCK_BREAK.matcher(lines[end]).matches()) end++;

            boolean hasExamples = false;
            for (int k = i + 1; k < end; k++)
                if (EXAMPLES.matcher(lines[k]).matches()) { hasExamples = true; break; }

            if (hasExamples) {
                lines[i] = m.group(1) + "Scenario Outline:" + m.group(2);
                names.add(m.group(2).trim());
            }
        }
        return new Result(String.join(eol, lines), names.size(), names);
    }
}
