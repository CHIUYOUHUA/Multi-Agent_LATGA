package Karate.agent;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 把腳本切成一個一個 Scenario，修復和驗證都只看被指定的那一段。 */
final class ScriptBlocks {

    private static final Pattern SCENARIO = Pattern.compile("^\\s*Scenario(?:\\s+Outline)?\\s*:\\s*(.*?)\\s*$");
    private static final Pattern STATUS_MATCH = Pattern.compile("match\\s*\\[([\\d,\\s]+)]\\s*contains\\s+responseStatus");
    private static final Pattern STATUS_STEP = Pattern.compile("^\\s*(?:Then|And|\\*)\\s+status\\s+(\\d+)\\s*$");
    private static final Pattern PATH_STEP = Pattern.compile("^\\s*(?:Given|And|When|\\*)\\s+path\\s+(.+?)\\s*$");
    private static final Pattern METHOD_STEP = Pattern.compile("^\\s*(?:When|And|\\*)\\s+method\\s+(\\w+)\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern PLACEHOLDER = Pattern.compile("<([A-Za-z_][^<>\\s]*)>");

    private static final Pattern REQUEST_NAME = Pattern.compile("^\\s*(?:Given|And|When|\\*)\\s+(param|header)\\s+([\\w.\\-]+)\\s*=");
    private static final Pattern BODY_KEY = Pattern.compile("[{,]\\s*['\"]?([A-Za-z_][\\w\\-]*)['\"]?\\s*:");

    private ScriptBlocks() {}

    /** @param text 這個 Scenario 的全文，不含它前面的註解 */
    record Block(String name, String text) {}

    record Parsed(String head, List<Block> blocks) {}

    static Parsed parse(String script) {
        List<String> lines = List.of(script.split("\r?\n", -1));
        StringBuilder head = new StringBuilder();
        List<Block> blocks = new ArrayList<>();
        String name = null;
        List<String> current = new ArrayList<>();
        for (String line : lines) {
            Matcher m = SCENARIO.matcher(line);
            if (m.matches()) {
                if (name != null) blocks.add(new Block(name, trimBlock(current)));
                name = m.group(1);
                current = new ArrayList<>();
            }
            if (name == null) head.append(line).append('\n');
            else current.add(line);
        }
        if (name != null) blocks.add(new Block(name, trimBlock(current)));
        return new Parsed(head.toString(), blocks);
    }

    /** 尾端的空行和註解屬於下一個 Scenario。 */
    private static String trimBlock(List<String> lines) {
        int end = lines.size();
        while (end > 1 && (lines.get(end - 1).isBlank() || lines.get(end - 1).trim().startsWith("#"))) end--;
        return String.join("\n", lines.subList(0, end));
    }

    static List<String> names(String script) {
        List<String> out = new ArrayList<>();
        parse(script).blocks().forEach(b -> out.add(b.name()));
        return out;
    }

    static String get(String script, String name) {
        for (Block b : parse(script).blocks()) if (b.name().equals(name)) return b.text();
        return null;
    }

    /** 只換掉一段；找不到回傳 null。 */
    static String replace(String script, String name, String newText) {
        String old = get(script, name);
        if (old == null) return null;
        String normalized = script.replace("\r\n", "\n");
        int i = normalized.indexOf(old);
        return i < 0 ? null : normalized.substring(0, i) + newText + normalized.substring(i + old.length());
    }

    record Table(List<String> header, List<List<String>> rows) {}

    /** Examples 表格；沒有就是空的。 */
    static Table table(String block) {
        List<String> rows = new ArrayList<>();
        boolean in = false;
        for (String line : block.split("\n")) {
            String t = line.trim();
            if (t.startsWith("Examples")) in = true;
            else if (in && t.startsWith("|")) rows.add(t);
        }
        if (rows.isEmpty()) return new Table(List.of(), List.of());
        List<List<String>> data = new ArrayList<>();
        for (int i = 1; i < rows.size(); i++) data.add(cells(rows.get(i)));
        return new Table(cells(rows.get(0)), data);
    }

    /** 換掉 Examples 指定列、指定欄的值。 */
    static String withExampleValue(String block, int row, int column, String value) {
        String[] lines = block.split("\n", -1);
        boolean in = false;
        int seen = -1;
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].trim();
            if (t.startsWith("Examples")) in = true;
            else if (in && t.startsWith("|") && seen++ == row) {
                List<String> cells = new ArrayList<>(cells(t));
                cells.set(column, value);
                lines[i] = lines[i].substring(0, lines[i].indexOf('|')) + "| " + String.join(" | ", cells) + " |";
            }
        }
        return String.join("\n", lines);
    }

    /** 在 Examples 補一個欄位，每一列都填同一個值。 */
    static String withExampleColumn(String block, String column, String value) {
        String[] lines = block.split("\n", -1);
        boolean in = false, header = true;
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].trim();
            if (t.startsWith("Examples")) in = true;
            else if (in && t.startsWith("|")) {
                lines[i] = lines[i].stripTrailing() + " " + (header ? column : value) + " |";
                header = false;
            }
        }
        return String.join("\n", lines);
    }

    /** 請求用到的東西：<佔位符>、param、header、body 的欄位。修復不能讓這些變少。 */
    static Set<String> requestItems(String block) {
        Set<String> out = new LinkedHashSet<>();
        for (String line : block.split("\n")) {
            String t = line.trim();
            if (t.startsWith("Examples")) break;
            if (t.startsWith("|") || t.startsWith("#") || t.matches("(?:Then|And|\\*)\\s+(?:match|status|assert)\\b.*") || SCENARIO.matcher(line).matches()) continue;
            Matcher p = PLACEHOLDER.matcher(line);
            while (p.find()) out.add("<" + p.group(1) + ">");
            Matcher named = REQUEST_NAME.matcher(line);
            if (named.find()) out.add(named.group(1) + " " + named.group(2));
            Matcher key = BODY_KEY.matcher(line);
            while (key.find()) out.add("body " + key.group(1));
        }
        return out;
    }

    /** 重跑一個 Scenario 需要的部分：它本身，加上前面提供資料給它的 Scenario；沒有 ODG 就是前面所有的 Scenario。 */
    static String subset(String script, String target, Karate.tools.OperationGraph graph, Karate.tools.SwaggerSpec spec) {
        Parsed parsed = parse(script);
        Set<String> sources = graph == null || graph.isEmpty() || spec == null ? null : sourcesOf(script, target, graph, spec);
        StringBuilder out = new StringBuilder(parsed.head());
        for (Block b : parsed.blocks()) {
            boolean isTarget = b.name().equals(target);
            if (isTarget || sources == null || provides(script, b.name(), sources, spec)) out.append(b.text()).append("\n\n");
            if (isTarget) break;
        }
        return out.toString();
    }

    private static Set<String> sourcesOf(String script, String target, Karate.tools.OperationGraph graph, Karate.tools.SwaggerSpec spec) {
        Set<String> out = new LinkedHashSet<>();
        for (Karate.tools.ScriptCalls.Call c : Karate.tools.ScriptCalls.parse(script)) {
            if (!c.scenarioName().equals(target)) continue;
            Karate.tools.SwaggerSpec.Endpoint ep = endpointOf(c, spec);
            if (ep != null) out.addAll(graph.sourcesOf(ep.key).keySet());
        }
        return out;
    }

    private static boolean provides(String script, String scenario, Set<String> sources, Karate.tools.SwaggerSpec spec) {
        for (Karate.tools.ScriptCalls.Call c : Karate.tools.ScriptCalls.parse(script)) {
            if (!c.scenarioName().equals(scenario)) continue;
            Karate.tools.SwaggerSpec.Endpoint ep = endpointOf(c, spec);
            if (ep != null && sources.contains(ep.key)) return true;
        }
        return false;
    }

    private static Karate.tools.SwaggerSpec.Endpoint endpointOf(Karate.tools.ScriptCalls.Call c, Karate.tools.SwaggerSpec spec) {
        return spec.matchEndpoint(c.method().toUpperCase(), c.path().replaceAll("<[^>]+>", "1"));
    }

    /** 這一段斷言允許的狀態碼。 */
    static Set<Integer> statusCodes(String block) {
        Set<Integer> out = new LinkedHashSet<>();
        for (String line : block.split("\n")) {
            Matcher m = STATUS_MATCH.matcher(line);
            if (m.find()) for (String c : m.group(1).split(",")) out.add(Integer.parseInt(c.trim()));
            m = STATUS_STEP.matcher(line);
            if (m.matches()) out.add(Integer.parseInt(m.group(1)));
        }
        return out;
    }

    static int assertionCount(String block) {
        int n = 0;
        for (String line : block.split("\n")) {
            String t = line.trim();
            if (t.startsWith("#")) continue;
            if (t.matches("(?:Then|And|\\*)\\s+(?:match|status|assert)\\b.*")) n++;
        }
        return n;
    }

    static List<String> paths(String block) {
        return steps(block, PATH_STEP);
    }

    static List<String> methods(String block) {
        List<String> out = new ArrayList<>();
        steps(block, METHOD_STEP).forEach(m -> out.add(m.toLowerCase()));
        return out;
    }

    private static List<String> steps(String block, Pattern p) {
        List<String> out = new ArrayList<>();
        for (String line : block.split("\n")) {
            Matcher m = p.matcher(line);
            if (m.matches()) out.add(m.group(1));
        }
        return out;
    }

    /** Examples 的所有列（含表頭），比對請求值有沒有被改。 */
    static List<String> exampleRows(String block) {
        List<String> out = new ArrayList<>();
        boolean in = false;
        for (String line : block.split("\n")) {
            String t = line.trim();
            if (t.startsWith("Examples")) in = true;
            else if (in && t.startsWith("|")) out.add(t.replaceAll("\\s*\\|\\s*", "|"));
        }
        return out;
    }

    /** 佔位符和 Examples 對不起來的地方；帶 ! 的欄位是變數，不用佔位符。 */
    static List<String> examplesProblems(Block b) {
        List<String> out = new ArrayList<>();
        boolean outline = false;
        StringBuilder steps = new StringBuilder();
        List<String> rows = new ArrayList<>();
        boolean in = false;
        for (String line : b.text().split("\n")) {
            String t = line.trim();
            if (SCENARIO.matcher(line).matches()) outline = t.startsWith("Scenario Outline");
            else if (t.startsWith("Examples")) in = true;
            else if (in && t.startsWith("|")) rows.add(t);
            else if (!in) steps.append(t).append('\n');
        }
        if (!outline) return out;
        if (rows.isEmpty()) {
            out.add(b.name() + "：Scenario Outline 沒有 Examples");
            return out;
        }
        List<String> header = cells(rows.get(0));
        Set<String> columns = new LinkedHashSet<>();
        header.forEach(h -> columns.add(h.endsWith("!") ? h.substring(0, h.length() - 1) : h));
        Matcher m = PLACEHOLDER.matcher(steps);
        while (m.find()) if (!columns.contains(m.group(1))) out.add(b.name() + "：<" + m.group(1) + "> 不在 Examples 表頭");
        for (int i = 1; i < rows.size(); i++) {
            int n = cells(rows.get(i)).size();
            if (n != header.size()) out.add(b.name() + "：Examples 第 " + i + " 列有 " + n + " 欄，表頭是 " + header.size() + " 欄");
        }
        return out;
    }

    private static List<String> cells(String row) {
        String t = row.trim();
        String inner = t.substring(1, t.endsWith("|") ? t.length() - 1 : t.length());
        List<String> out = new ArrayList<>();
        for (String c : inner.split("(?<!\\\\)\\|", -1)) out.add(c.trim());
        return out;
    }
}
