package Karate.agent;

import Karate.tools.KarateScriptFixer;
import Karate.tools.ScenarioCleaner;
import Karate.tools.SwaggerSpec;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;

import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * A 線修復的工具：都只改被指定的 Scenario，真正能不能留下來由 RepairGuard 決定。
 * 工具不丟例外，結果用文字回傳，Agent 看得懂才能決定下一步。
 */
final class ScriptRepairTools {

    private static final Pattern BARE_PLACEHOLDER = Pattern.compile("^(\\s*(?:Given|And|When|\\*)\\s+(?:param|header)\\s+\\S+\\s*=\\s*)(<[^>'\"]+>)\\s*$");
    private static final Pattern EXTRA_AUTH = Pattern.compile("(?i)^\\s*(?:Given|And|When|\\*)\\s+(?:header\\s+(?:x-api-key|authorization|api-key|apikey)\\b|def\\s+\\w*api_?key\\w*\\s*=).*$");
    private static final int MAX_PATH_DISTANCE = 3;

    private final SwaggerSpec spec;
    private final String target;
    private final List<String> applied = new ArrayList<>();
    private String script;

    ScriptRepairTools(String script, String target, SwaggerSpec spec) {
        this.script = script;
        this.target = target;
        this.spec = spec;
    }

    String script()         { return script; }
    List<String> applied()  { return applied; }

    String apply(String name, String after) {
        if (after == null || after.equals(script)) return name + "：沒有任何改變";
        script = after;
        applied.add(name);
        String now = ScriptBlocks.get(script, target);
        return name + "：已修改。" + (now == null ? "" : "現在的片段：\n" + now);
    }

    /** 只把修法用在目標 Scenario；其他 Scenario 有同樣的問題也不會動到。 */
    private String scoped(UnaryOperator<String> fix) {
        String block = ScriptBlocks.get(script, target);
        if (block == null) return fix.apply(script);
        ScriptBlocks.Parsed fixed = ScriptBlocks.parse(fix.apply(ScriptBlocks.parse(script).head() + block + "\n"));
        List<String> out = new ArrayList<>();
        fixed.blocks().forEach(b -> out.add(b.text()));
        return ScriptBlocks.replace(script, target, String.join("\n\n", out));
    }

    @Tool("修正語法和格式：引號、縮排、Examples 表格對齊、重複步驟。")
    public String fixSyntax() {
        return apply("fixSyntax", scoped(s -> new KarateScriptFixer().fixFormatOnly(s).getFixedContent()));
    }

    @Tool("把 param 和 header 裡沒加引號的佔位符補上引號。")
    public String quotePlaceholders() {
        return apply("quotePlaceholders", scoped(s -> {
            String[] lines = s.split("\n", -1);
            for (int i = 0; i < lines.length; i++) lines[i] = BARE_PLACEHOLDER.matcher(lines[i]).replaceAll("$1'$2'");
            return String.join("\n", lines);
        }));
    }

    @Tool("把同時有 4xx 和 5xx 的混合斷言拆開。")
    public String splitMixedAssertions() {
        return apply("splitMixedAssertions", scoped(ScenarioCleaner::splitMixedStatusAssertions));
    }

    @Tool("腳本沒有 Background 時補上，url 用 Swagger 的 server。")
    public String addBackground() {
        if (script.contains("Background:")) return "addBackground：已經有 Background";
        String url = spec == null ? null : spec.serverUrl();
        if (url == null) return "addBackground：Swagger 沒有 server URL，做不到";
        int i = script.indexOf('\n');
        if (i < 0) return "addBackground：找不到 Feature 行";
        return apply("addBackground", script.substring(0, i + 1) + "\n  Background:\n    * url '" + url + "'\n" + script.substring(i + 1));
    }

    @Tool("移除 Background 裡 Swagger 沒要求的 API Key 或認證 Header。Swagger 有要求認證時不會動。")
    public String removeExtraAuth() {
        if (spec == null) return "removeExtraAuth：沒有 Swagger，做不到";
        if (!spec.authSchemes().isEmpty()) return "removeExtraAuth：Swagger 有要求認證，不能移除";
        String text = script.replace("\r\n", "\n");
        String head = ScriptBlocks.parse(text).head();
        if (!text.startsWith(head)) return "removeExtraAuth：找不到 Background";
        List<String> kept = new ArrayList<>();
        for (String line : head.split("\n", -1)) if (!EXTRA_AUTH.matcher(line).matches()) kept.add(line);
        return apply("removeExtraAuth", String.join("\n", kept) + text.substring(head.length()));
    }

    @Tool("路徑寫錯時，換成 Swagger 裡最接近的路徑；找不到相近的路徑就不改。")
    public String fixScenarioPath() {
        if (spec == null) return "fixScenarioPath：沒有 Swagger，做不到";
        String block = ScriptBlocks.get(script, target);
        if (block == null || ScriptBlocks.paths(block).isEmpty()) return "fixScenarioPath：找不到路徑";
        String raw = ScriptBlocks.paths(block).get(0);
        if (!raw.matches("'[^'+]*'")) return "fixScenarioPath：路徑不是單純的字串，請改用別的工具";
        String old = raw.substring(1, raw.length() - 1);
        String best = closestPath(old);
        if (best == null) return "fixScenarioPath：Swagger 裡沒有相近的路徑";
        return apply("fixScenarioPath", ScriptBlocks.replace(script, target, block.replace(raw, "'" + best + "'")));
    }

    /** 段數相同的 Swagger 路徑裡最接近的一個；路徑參數換回腳本原本的佔位符。 */
    private String closestPath(String old) {
        String[] have = old.split("/", -1);
        String best = null;
        int bestDistance = MAX_PATH_DISTANCE + 1;
        for (String candidate : spec.paths()) {
            String[] want = candidate.split("/", -1);
            if (want.length != have.length) continue;
            StringBuilder out = new StringBuilder();
            int distance = 0;
            for (int i = 0; i < want.length; i++) {
                boolean param = want[i].startsWith("{");
                if (i > 0) out.append('/');
                if (param) out.append(have[i].startsWith("<") ? have[i] : "<" + want[i].substring(1, want[i].length() - 1) + ">");
                else {
                    out.append(want[i]);
                    distance += editDistance(have[i], want[i]);
                }
            }
            if (distance < bestDistance) {
                bestDistance = distance;
                best = out.toString();
            }
        }
        return best == null || best.equals(old) ? null : best;
    }

    private static int editDistance(String a, String b) {
        int[] previous = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) previous[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            int[] current = new int[b.length() + 1];
            current[0] = i;
            for (int j = 1; j <= b.length(); j++)
                current[j] = Math.min(Math.min(current[j - 1], previous[j]) + 1, previous[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
            previous = current;
        }
        return previous[b.length()];
    }

    @Tool("找不到相近的路徑時才用：移除這個路徑不在 Swagger 裡的 Scenario。")
    public String removeMissingPaths() {
        if (spec == null) return "removeMissingPaths：沒有 Swagger，做不到";
        return apply("removeMissingPaths", scoped(s -> ScenarioCleaner.removeNonExistentEndpointScenarios(s, spec.paths())));
    }

    @Tool("工具都修不好時才用：由你寫出修好的整個 Scenario 覆蓋上去。不能動名稱、Given path 和狀態碼斷言，改了會被還原。")
    public String replaceScenario(@P("修好的整個 Scenario，只有 Scenario 本身，不要 Markdown") String newScenario) {
        if (ScriptBlocks.get(script, target) == null) return "replaceScenario：找不到 Scenario " + target;
        if (newScenario == null || !newScenario.contains("Scenario")) return "replaceScenario：內容不是 Scenario";
        return apply("replaceScenario", ScriptBlocks.replace(script, target, newScenario.trim()));
    }

    @Tool("整份腳本讀不進去，或要改 Background 時才用：由你寫出修好的整份腳本覆蓋上去。Scenario 名稱和數量、路徑、HTTP 方法、狀態碼斷言都不能變。")
    public String replaceScript(@P("修好的整份腳本，從 Feature 開始，不要 Markdown") String newScript) {
        if (!ScriptFindings.WHOLE.equals(target) && !ScriptFindings.BACKGROUND.equals(target)) return "replaceScript：這次只能修 Scenario " + target + "，請用 replaceScenario";
        if (newScript == null || !newScript.contains("Feature")) return "replaceScript：內容不是 Karate 腳本";
        return apply("replaceScript", newScript.trim() + "\n");
    }
}
