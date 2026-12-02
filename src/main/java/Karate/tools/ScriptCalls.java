package Karate.tools;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 找出 Karate 腳本實際呼叫了哪些端點（path + method 配對）。覆蓋率和 Swagger 驗證都用這一份。
 *
 * path 的寫法都轉成同一種形式：'/a/<id>'、'a', <id>、'a', id、'/a/' + id 都會變成 /a/&lt;id&gt;。
 * 一個 Scenario 可以有多次呼叫（串接呼叫）。
 */
public final class ScriptCalls {

    private ScriptCalls() {}

    /** @param path 整理過的路徑；參數一律寫成 &lt;name&gt; */
    public record Call(int scenarioIndex, String scenarioName, String method, String path) {
        public String endpoint() { return method + " " + path; }
    }

    private static final String STEP = "^\\s*(?:Given|When|Then|And|But|\\*)\\s+";
    private static final Pattern SCENARIO =
            Pattern.compile("^\\s*Scenario(?:\\s+Outline|\\s+Template)?\\s*:\\s*(.*)$");
    private static final Pattern PATH_STEP = Pattern.compile(STEP + "path\\s+(.+)$");
    private static final Pattern URL_STEP = Pattern.compile(STEP + "url\\s+['\"](https?://[^/'\"]+)(/[^'\"]*)['\"].*$");
    private static final Pattern METHOD_STEP =
            Pattern.compile(STEP + "method\\s+(\\w+)\\b.*$", Pattern.CASE_INSENSITIVE);

    public static List<Call> parse(String script) {
        List<Call> calls = new ArrayList<>();
        if (script == null) return calls;

        int index = -1;
        String name = "";
        String pendingPath = null;
        for (String line : script.split("\\R")) {
            if (line.trim().startsWith("#")) continue;

            Matcher m = SCENARIO.matcher(line);
            if (m.matches()) {
                index++;
                name = m.group(1).trim();
                pendingPath = null;
                continue;
            }
            if (index < 0) continue;       // Background 的 url 是基底位址，不算呼叫

            m = PATH_STEP.matcher(line);
            if (m.matches()) {
                pendingPath = normalize(m.group(1));
                continue;
            }
            m = URL_STEP.matcher(line);
            if (m.matches()) {
                pendingPath = m.group(2);
                continue;
            }
            m = METHOD_STEP.matcher(line);
            if (m.matches() && pendingPath != null) {
                calls.add(new Call(index, name, m.group(1).toUpperCase(), pendingPath));
                pendingPath = null;
            }
        }
        return calls;
    }

    /** path 步驟的引數 → /a/&lt;id&gt;；有看不懂的片段回傳 null。 */
    static String normalize(String args) {
        String rest = args.replaceAll("\\s+#.*$", "").trim();
        StringBuilder path = new StringBuilder();
        for (String segment : rest.split(",")) {
            StringBuilder piece = new StringBuilder();
            for (String raw : segment.split("\\+")) {
                String token = raw.trim();
                if (token.matches("'[^']*'") || token.matches("\"[^\"]*\"")) {
                    piece.append(token, 1, token.length() - 1);
                } else if (token.matches("<[^>]+>")) {
                    piece.append(token);
                } else if (token.matches("[A-Za-z_$][\\w$]*")) {
                    piece.append('<').append(token).append('>');
                } else if (token.matches("[\\w.\\-~]+")) {
                    piece.append(token);
                } else {
                    return null;
                }
            }
            String p = piece.toString().replaceAll("^/+|/+$", "");
            if (!p.isEmpty()) path.append('/').append(p);
        }
        return path.length() == 0 ? null : path.toString();
    }
}
