package Karate.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 測試案例精簡（方法 F）：修復完的腳本，依實測結果合併 Examples 列。
 *
 *   1. 整份腳本先跑一次，記錄每一列的結果
 *   2. 不符預期、5xx、一列改了不只一個值的列保留，不合併
 *   3. 符合預期的正向列：同一個 Outline 用 Each-choice 合併
 *   4. 符合預期的負向列：分成路徑參數錯誤、必填缺失或 null、一般欄位錯誤三組，各自合併
 *      （body 形狀錯誤、Content-Type 錯誤每列本來就是整段不同，不合併）
 *   5. 合併的列再跑一次，結果不同就對半拆開再跑，拆到單列就換回原本的列
 *   6. 依 ODG 排序：提供資料的端點先跑，DELETE 最後
 *
 * 用完的參數補 B 線的基準列（真的被 API 接受過的值）；找不到基準列的端點不合併。
 * 特殊值的 Outline（reqBody! 這類）和一般 Outline 本來就分開，所以特殊值只會和特殊值合併。
 */
public final class Minimizer {

    /** 合併後再驗證、對半拆的最多輪數 */
    public static final int MAX_VERIFY_ROUNDS = 8;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern OUTLINE = Pattern.compile("^\\s*Scenario Outline:\\s*(.*)$");
    private static final Pattern SCENARIO = Pattern.compile("^\\s*Scenario(?: Outline)?:\\s*(.*)$");
    private static final Pattern EXAMPLES = Pattern.compile("^\\s*Examples:\\s*$");
    private static final Pattern PATH_STEP = Pattern.compile("^\\s*(?:Given|And|When|\\*)\\s+path\\s+(.+)$");
    private static final Pattern NUMBER_COMMENT = Pattern.compile("^(\\s*)#\\d{3}\\s*$");
    private static final String BODY_COLUMN = "reqBody!";
    private static final String CONTENT_TYPE_COLUMN = "contentType!";
    private static final String MISSING = "\u0000缺少";

    static final String POSITIVE = "正向";
    static final String PATH = "路徑參數錯誤";
    static final String REQUIRED = "必填缺失或 null";
    static final String FIELD = "一般欄位錯誤";

    /**
     * @param mapping 每個合併的列來自哪些原始列（寫進指標檔）
     * @param notes   給 log 看的說明，包含「合在一起才出錯」的組合
     */
    public record Result(String content, int rowsBefore, int rowsAfter, int verifyRuns, int splits,
                         List<Map<String, Object>> mapping, List<String> notes) {}

    private Minimizer() {}

    /** Scenario 前面屬於它的行：註解（#001、API_BUG）和 Karate 標籤（分等級加的 @important） */
    private static boolean isHeadLine(String line) {
        String t = line.trim();
        return t.startsWith("#") || t.startsWith("@");
    }

    // ════════════════════════════════════════════════════════════════════════
    // 入口
    // ════════════════════════════════════════════════════════════════════════

    /**
     * @param bases  端點 → B 線的基準列；沒有的端點不合併
     * @param runner 用 Karate 真的跑一份腳本，回傳逐列結果
     */
    public static Result minimize(String script, SwaggerSpec spec, Map<String, Map<String, String>> bases,
                                  OperationGraph graph, Function<String, List<KarateExecutor.ScenarioRecord>> runner,
                                  String metricsName) {
        return minimize(script, spec, bases, graph, runner, metricsName, true);
    }

    /**
     * 快速檢查版：只合併正向列，負向的 Outline 只留找到問題的（API_BUG / API_SUSPECT）。
     * 負向列合併時，第一個錯誤就讓請求被拒絕，其他欄位的錯誤會被遮住（Myers 的單一不合法類別原則），所以不合併。
     */
    public static Result quickCheck(String script, SwaggerSpec spec, Map<String, Map<String, String>> bases,
                                    OperationGraph graph, Function<String, List<KarateExecutor.ScenarioRecord>> runner,
                                    String metricsName) {
        return minimize(withoutPlainNegatives(script, spec), spec, bases, graph, runner, metricsName, false);
    }

    /** 拿掉預期被拒絕、而且沒有標記找到問題的 Scenario。 */
    static String withoutPlainNegatives(String script, SwaggerSpec spec) {
        String[] lines = script.replace("\r\n", "\n").split("\n", -1);
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < lines.length) {
            if (!SCENARIO.matcher(lines[i]).matches()) {
                out.add(lines[i++]);
                continue;
            }
            int end = i + 1;
            while (end < lines.length && !SCENARIO.matcher(lines[end]).matches()) end++;
            // 前面的註解（#001、API_BUG）屬於這個 Scenario
            int head = out.size();
            while (head > 0 && isHeadLine(out.get(head - 1))) head--;
            List<String> comments = new ArrayList<>(out.subList(head, out.size()));
            String block = String.join("\n", List.of(lines).subList(i, end));
            boolean finding = comments.stream().anyMatch(c -> c.contains("API_BUG") || c.contains("API_SUSPECT"));
            boolean negative = block.contains(StatusSets.NEG_4XX_MATCH) && !block.contains(StatusSets.POSITIVE_MATCH);
            if (negative && !finding) {
                out.subList(head, out.size()).clear();
            } else {
                out.addAll(List.of(lines).subList(i, end));
            }
            i = end;
        }
        return String.join("\n", out);
    }

    private static Result minimize(String script, SwaggerSpec spec, Map<String, Map<String, String>> bases,
                                   OperationGraph graph, Function<String, List<KarateExecutor.ScenarioRecord>> runner,
                                   String metricsName, boolean mergeNegatives) {
        List<String> notes = new ArrayList<>();
        String[] lines = script.replace("\r\n", "\n").split("\n", -1);

        // 1. 每一列單獨跑一次
        List<Outline> outlines = parse(lines, spec);
        if (!mergeNegatives) outlines.forEach(o -> o.keepNegatives = true);
        int rowsBefore = outlines.stream().mapToInt(o -> o.rows.size()).sum();
        Rendered first = render(lines, outlines, true);
        Map<Integer, Boolean> ok = results(first, runner.apply(first.text));
        int runs = 1;
        for (Outline o : outlines) for (Row r : o.rows) r.passed = ok.getOrDefault(first.lineOf.get(r.unit), false);

        // 2～4. 分組合併
        for (Outline o : outlines) plan(o, bases == null || o.endpointKey == null ? null : bases.get(o.endpointKey));

        // 5. 合併的列再跑一次，失敗就對半拆
        int splits = 0;
        for (int round = 0; round < MAX_VERIFY_ROUNDS; round++) {
            List<Unit> pending = new ArrayList<>();
            for (Outline o : outlines) for (Unit u : o.units) if (u.merged() && !u.verified) pending.add(u);
            if (pending.isEmpty()) break;
            Rendered r = render(lines, outlines, false);
            Map<Integer, Boolean> res = results(r, runner.apply(r.text));
            runs++;
            for (Outline o : outlines) {
                List<Unit> next = new ArrayList<>();
                for (Unit u : o.units) {
                    if (!u.merged() || u.verified) {
                        next.add(u);
                    } else if (res.getOrDefault(r.lineOf.get(u), false)) {
                        u.verified = true;
                        next.add(u);
                    } else {
                        splits++;
                        if (u.rows.size() == 2) notes.add("合在一起才出錯：" + o.name + " " + u.rows.get(0).text.trim() + " + " + u.rows.get(1).text.trim());
                        int half = (u.rows.size() + 1) / 2;
                        next.addAll(mergeGroup(o, u.group, u.rows.subList(0, half)));
                        next.addAll(mergeGroup(o, u.group, u.rows.subList(half, u.rows.size())));
                    }
                }
                o.units = next;
            }
        }
        // 輪數用完還沒驗證的合併列換回原本的列
        for (Outline o : outlines) {
            List<Unit> next = new ArrayList<>();
            for (Unit u : o.units) {
                if (u.merged() && !u.verified) u.rows.forEach(row -> next.add(row.unit));
                else next.add(u);
            }
            o.units = next;
        }

        // 寫出最後的腳本和對應關係
        List<Map<String, Object>> mapping = new ArrayList<>();
        for (Outline o : outlines) {
            for (Unit u : o.units) {
                if (!u.merged()) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("scenario", o.name);
                m.put("group", u.group);
                m.put("mergedRow", rowText(o, u).trim());
                m.put("originalRows", u.rows.stream().map(r -> r.text.trim()).toList());
                mapping.add(m);
            }
            if (o.units.size() < o.rows.size())
                o.comment = "# 精簡：" + o.rows.size() + " 列合併成 " + o.units.size() + " 列（"
                        + String.join("、", o.units.stream().filter(Unit::merged).map(u -> u.group).distinct().toList())
                        + "），原始列記錄在 output/metrics/" + metricsName + ".json";
        }
        String content = render(lines, outlines, false).text;
        content = orderByGraph(content, spec, graph);
        int rowsAfter = outlines.stream().mapToInt(o -> o.units.size()).sum();
        return new Result(content, rowsBefore, rowsAfter, runs, splits, mapping, notes);
    }

    // ════════════════════════════════════════════════════════════════════════
    // 解析
    // ════════════════════════════════════════════════════════════════════════

    private static final class Outline {
        String name;
        int start, examplesHeader, end;          // 行號（0 起算）；end 不含
        String endpointKey;
        boolean positive, negative;
        List<String> headers = new ArrayList<>();
        Set<String> pathColumns = new LinkedHashSet<>();
        List<Row> rows = new ArrayList<>();
        List<Unit> units = new ArrayList<>();
        /** body 的欄位順序（以第一列為準），重組 JSON 時照這個順序 */
        List<String> bodyOrder = new ArrayList<>();
        /** 基準列的儲存格，合併時用完的欄位補這裡的值 */
        Map<String, String> baseCells = Map.of();
        String comment;
        String indent = "      ";
        /** 負向列不合併（快速檢查版） */
        boolean keepNegatives;
    }

    private static final class Row {
        String text;
        Map<String, String> cells;             // 欄位 → 值；body 拆成 reqBody!/a/b
        boolean bodyIsObject = true;
        boolean passed;
        Unit unit;
    }

    /** 腳本裡的一列：原本的列（rows 只有它自己、cells 是 null）或合併出來的列。 */
    private static final class Unit {
        final List<Row> rows;
        final Map<String, String> cells;
        final String group;
        boolean verified;

        Unit(List<Row> rows, Map<String, String> cells, String group) {
            this.rows = rows;
            this.cells = cells;
            this.group = group;
        }

        boolean merged() { return cells != null; }
    }

    private static List<Outline> parse(String[] lines, SwaggerSpec spec) {
        List<Outline> out = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            Matcher m = OUTLINE.matcher(lines[i]);
            if (!m.matches()) continue;
            Outline o = new Outline();
            o.name = m.group(1).trim();
            o.start = i;
            int end = i + 1;
            while (end < lines.length && !SCENARIO.matcher(lines[end]).matches()) end++;
            while (end > i + 1 && (lines[end - 1].isBlank() || isHeadLine(lines[end - 1]))) end--;
            o.end = end;
            o.examplesHeader = -1;
            for (int k = i + 1; k < end; k++) {
                if (EXAMPLES.matcher(lines[k]).matches()) {
                    o.examplesHeader = k + 1;
                    break;
                }
            }
            if (o.examplesHeader < 0 || o.examplesHeader >= end || !lines[o.examplesHeader].trim().startsWith("|")) continue;

            String block = String.join("\n", List.of(lines).subList(i, end));
            List<ScriptCalls.Call> calls = ScriptCalls.parse(block);
            SwaggerSpec.Endpoint ep = calls.size() == 1 ? spec.matchEndpoint(calls.get(0).method(), calls.get(0).path()) : null;
            o.endpointKey = ep == null ? null : ep.key;
            o.positive = block.contains(StatusSets.POSITIVE_MATCH);
            o.negative = block.contains(StatusSets.NEG_4XX_MATCH);
            // 預期被拒絕卻成功、API 錯誤的 Outline 是找到的問題，不合併
            for (int k = i - 1; k >= 0 && isHeadLine(lines[k]); k--)
                if (lines[k].contains("API_SUSPECT") || lines[k].contains("API_BUG")) o.endpointKey = null;

            for (int k = i + 1; k < o.examplesHeader; k++) {
                Matcher p = PATH_STEP.matcher(lines[k]);
                if (!p.matches()) continue;
                Matcher ph = Pattern.compile("<([^>]+)>").matcher(p.group(1));
                while (ph.find()) o.pathColumns.add(ph.group(1));
            }
            o.headers = cells(lines[o.examplesHeader]);
            o.indent = lines[o.examplesHeader].substring(0, lines[o.examplesHeader].indexOf('|'));
            for (int k = o.examplesHeader + 1; k < end && lines[k].trim().startsWith("|"); k++) {
                Row r = new Row();
                r.text = lines[k];
                r.cells = explode(o, cells(lines[k]), r);
                r.unit = new Unit(List.of(r), null, null);
                o.rows.add(r);
                o.units.add(r.unit);
            }
            out.add(o);
        }
        return out;
    }

    private static List<String> cells(String line) {
        String t = line.trim();
        t = t.substring(1, t.endsWith("|") && !t.endsWith("\\|") ? t.length() - 1 : t.length());
        List<String> out = new ArrayList<>();
        for (String c : t.split("(?<!\\\\)\\|", -1)) out.add(c.trim());
        return out;
    }

    /** 一列的儲存格；body 欄位拆成每個屬性一格，才能一個屬性一個屬性比較。 */
    private static Map<String, String> explode(Outline o, List<String> raw, Row row) {
        Map<String, String> out = new LinkedHashMap<>();
        for (int i = 0; i < o.headers.size(); i++) {
            String h = o.headers.get(i);
            String cell = i < raw.size() ? raw.get(i) : "";
            if (!BODY_COLUMN.equals(h)) {
                out.put(h, cell);
                continue;
            }
            JsonNode node;
            try {
                node = JSON.readTree(cell.replace("\\|", "|"));
            } catch (Exception e) {
                node = null;
            }
            if (node == null || !node.isObject()) {
                row.bodyIsObject = false;
                out.put(h, cell);
                continue;
            }
            flatten(node, BODY_COLUMN, out);
            for (String k : out.keySet()) if (k.startsWith(BODY_COLUMN + "/") && !o.bodyOrder.contains(k)) o.bodyOrder.add(k);
        }
        return out;
    }

    /** 物件往下拆，陣列和其他值當成一格。 */
    private static void flatten(JsonNode node, String prefix, Map<String, String> out) {
        if (node.isObject() && !node.isEmpty()) {
            node.fields().forEachRemaining(e -> flatten(e.getValue(), prefix + "/" + e.getKey(), out));
        } else {
            out.put(prefix, node.toString());
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 分組和合併
    // ════════════════════════════════════════════════════════════════════════

    private static void plan(Outline o, Map<String, String> base) {
        if (o.endpointKey == null || base == null || o.positive == o.negative || o.rows.size() < 2) return;
        if (o.negative && o.keepNegatives) return;
        if (o.headers.contains(CONTENT_TYPE_COLUMN) && o.rows.stream().allMatch(r -> !"null".equals(r.cells.get(CONTENT_TYPE_COLUMN)))) return;

        Map<String, String> baseCells = baseCells(o, base);
        Map<String, List<Row>> groups = new LinkedHashMap<>();
        for (Row r : o.rows) {
            if (!r.passed || !r.bodyIsObject) continue;
            if (o.headers.contains(CONTENT_TYPE_COLUMN) && !"null".equals(r.cells.get(CONTENT_TYPE_COLUMN))) continue;
            Map<String, String> diff = diff(r.cells, baseCells);
            if (diff.size() != 1) continue;
            Map.Entry<String, String> d = diff.entrySet().iterator().next();
            String group = o.positive ? POSITIVE : o.pathColumns.contains(d.getKey()) ? PATH
                    : MISSING.equals(d.getValue()) || (d.getKey().endsWith("!") || d.getKey().startsWith(BODY_COLUMN)) && "null".equals(d.getValue()) ? REQUIRED
                    : FIELD;
            groups.computeIfAbsent(group, g -> new ArrayList<>()).add(r);
        }
        o.baseCells = baseCells;

        List<Unit> next = new ArrayList<>();
        Set<Row> placed = new LinkedHashSet<>();
        for (Unit u : o.units) {
            Row r = u.rows.get(0);
            if (placed.contains(r)) continue;
            List<Row> group = groups.values().stream().filter(g -> g.contains(r)).findFirst().orElse(null);
            if (group == null) {
                next.add(u);
                continue;
            }
            String name = groups.entrySet().stream().filter(e -> e.getValue() == group).findFirst().get().getKey();
            next.addAll(mergeGroup(o, name, group));
            placed.addAll(group);
        }
        o.units = next;
    }

    /** 基準列的儲存格：從 B 線的基準列換算；換算不出來（例如 LLM 自己的欄位名稱）就用這一欄最常出現的值。 */
    private static Map<String, String> baseCells(Outline o, Map<String, String> base) {
        Map<String, String> out = new LinkedHashMap<>();
        Set<String> keys = new LinkedHashSet<>();
        for (Row r : o.rows) keys.addAll(r.cells.keySet());
        for (String k : keys) {
            Map<String, Integer> count = new LinkedHashMap<>();
            for (Row r : o.rows) count.merge(r.cells.getOrDefault(k, MISSING), 1, Integer::sum);
            String fromBase = fromBase(k, base);
            out.put(k, fromBase != null && count.containsKey(fromBase) ? fromBase
                    : count.entrySet().stream().max(Map.Entry.comparingByValue()).get().getKey());
        }
        return out;
    }

    private static String fromBase(String key, Map<String, String> base) {
        if (key.startsWith(BODY_COLUMN + "/")) {
            String param = key.substring(BODY_COLUMN.length() + 1).replace('/', '.');
            String v = base.get(param);
            if (v == null) return null;
            return v.matches("-?\\d+(\\.\\d+)?|true|false") ? v : JSON.getNodeFactory().textNode(v).toString();
        }
        if (key.startsWith("q_") && key.endsWith("!")) {
            for (Map.Entry<String, String> e : base.entrySet())
                if (("q_" + e.getKey().replaceAll("\\W", "_") + "!").equals(key)) return JSON.getNodeFactory().textNode(e.getValue()).toString();
            return "null";
        }
        return base.get(key);
    }

    private static Map<String, String> diff(Map<String, String> cells, Map<String, String> baseCells) {
        Map<String, String> out = new LinkedHashMap<>();
        Set<String> keys = new LinkedHashSet<>(baseCells.keySet());
        keys.addAll(cells.keySet());
        for (String k : keys) {
            String v = cells.getOrDefault(k, MISSING);
            if (!v.equals(baseCells.getOrDefault(k, MISSING))) out.put(k, v);
        }
        return out;
    }

    /**
     * Each-choice：每個欄位的值依序排開，第 k 列放每個欄位的第 k 個值，用完的欄位補基準值。
     * 合併後的列數等於值最多的那個欄位有幾個值；沒有變少就保留原本的列。
     */
    private static List<Unit> mergeGroup(Outline o, String group, List<Row> rows) {
        if (rows.size() < 2) return rows.stream().map(r -> r.unit).toList();
        Map<String, Map<String, List<Row>>> values = new LinkedHashMap<>();
        for (Row r : rows)
            diff(r.cells, o.baseCells).forEach((k, v) -> values.computeIfAbsent(k, x -> new LinkedHashMap<>()).computeIfAbsent(v, x -> new ArrayList<>()).add(r));
        int n = values.values().stream().mapToInt(Map::size).max().orElse(0);
        if (n >= rows.size()) return rows.stream().map(r -> r.unit).toList();

        List<Unit> out = new ArrayList<>();
        for (int k = 0; k < n; k++) {
            Map<String, String> cells = new LinkedHashMap<>(o.baseCells);
            List<Row> from = new ArrayList<>();
            for (Map.Entry<String, Map<String, List<Row>>> e : values.entrySet()) {
                List<Map.Entry<String, List<Row>>> vs = new ArrayList<>(e.getValue().entrySet());
                if (k >= vs.size()) continue;
                cells.put(e.getKey(), vs.get(k).getKey());
                from.addAll(vs.get(k).getValue());
            }
            out.add(from.size() == 1 ? from.get(0).unit : new Unit(from, cells, group));
        }
        return out;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 輸出
    // ════════════════════════════════════════════════════════════════════════

    private record Rendered(String text, Map<Unit, Integer> lineOf, Map<Integer, Unit> unitAt,
                            Map<String, List<Unit>> unitsByName) {}

    /** @param originals true 時每個 Outline 都照原本的列輸出（第一次執行用） */
    private static Rendered render(String[] lines, List<Outline> outlines, boolean originals) {
        Map<Integer, Outline> byHeader = new HashMap<>();
        Map<Integer, Outline> byStart = new HashMap<>();
        for (Outline o : outlines) {
            byHeader.put(o.examplesHeader, o);
            byStart.put(o.start, o);
        }
        List<String> out = new ArrayList<>();
        Map<Unit, Integer> lineOf = new HashMap<>();
        Map<Integer, Unit> unitAt = new HashMap<>();
        Map<String, List<Unit>> byName = new HashMap<>();
        // 同名的 Outline 不能用「名稱 + 第幾列」找結果，第二個的第 k 列會對到第一個的第 k 列
        Map<String, Long> nameCount = new HashMap<>();
        for (Outline o : outlines) nameCount.merge(o.name, 1L, Long::sum);
        for (int i = 0; i < lines.length; i++) {
            Outline s = byStart.get(i);
            if (s != null && !originals && s.comment != null) out.add(lines[i].substring(0, lines[i].indexOf('S')) + s.comment);
            out.add(lines[i]);
            Outline o = byHeader.get(i);
            if (o == null) continue;
            List<Unit> units = originals ? o.rows.stream().map(r -> r.unit).toList() : o.units;
            for (Unit u : units) {
                out.add(u.merged() ? rowText(o, u) : u.rows.get(0).text);
                lineOf.put(u, out.size());
                unitAt.put(out.size(), u);
                if (nameCount.get(o.name) == 1) byName.computeIfAbsent(o.name, x -> new ArrayList<>()).add(u);
            }
            i += o.rows.size();
        }
        return new Rendered(String.join("\n", out), lineOf, unitAt, byName);
    }

    private static String rowText(Outline o, Unit u) {
        List<String> cells = new ArrayList<>();
        for (String h : o.headers) {
            if (BODY_COLUMN.equals(h) && u.cells.keySet().stream().anyMatch(k -> k.startsWith(BODY_COLUMN + "/"))) {
                cells.add(body(o, u.cells).replace("|", "\\|"));
            } else {
                cells.add(u.cells.getOrDefault(h, ""));
            }
        }
        return o.indent + "| " + String.join(" | ", cells) + " |";
    }

    /** 拆開的 body 欄位組回 JSON，順序照第一列。 */
    private static String body(Outline o, Map<String, String> cells) {
        List<String> keys = new ArrayList<>(o.bodyOrder);
        for (String k : cells.keySet()) if (k.startsWith(BODY_COLUMN + "/") && !keys.contains(k)) keys.add(k);
        ObjectNode root = JSON.createObjectNode();
        for (String k : keys) {
            String v = cells.get(k);
            if (v == null || MISSING.equals(v)) continue;
            String[] path = k.substring(BODY_COLUMN.length() + 1).split("/");
            ObjectNode cur = root;
            for (int i = 0; i < path.length - 1; i++) cur = cur.has(path[i]) && cur.get(path[i]).isObject() ? (ObjectNode) cur.get(path[i]) : cur.putObject(path[i]);
            try {
                cur.set(path[path.length - 1], JSON.readTree(v));
            } catch (Exception e) {
                cur.put(path[path.length - 1], v);
            }
        }
        return root.toString();
    }

    /** 每一列有沒有符合預期：通過而且不是 5xx。找不到結果的列當成不符合。 */
    private static Map<Integer, Boolean> results(Rendered r, List<KarateExecutor.ScenarioRecord> records) {
        Map<Integer, Boolean> out = new HashMap<>();
        for (KarateExecutor.ScenarioRecord rec : records) {
            if (rec.isSkipped()) continue;
            // 沒有 HTTP 呼叫的 Scenario 狀態碼是 null
            Integer status = rec.getActualStatus();
            boolean ok = rec.isPassed() && (status == null || status < 500);
            Integer line = r.unitAt.containsKey(rec.getLine()) ? Integer.valueOf(rec.getLine()) : null;
            if (line == null && rec.isOutlineExample()) {
                List<Unit> units = r.unitsByName.get(rec.getName());
                int idx = rec.getExampleIndex();
                if (units != null && idx >= 0 && idx < units.size()) line = r.lineOf.get(units.get(idx));
            }
            if (line != null) out.put(line, ok);
        }
        return out;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 6. 依 ODG 排序
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 提供資料的端點排在前面；沒有 ODG 或有循環時依 POST、GET、PUT、DELETE。DELETE 一律最後。
     * 只改順序，每個 Scenario 仍然自己建立和清理資料。
     */
    public static String orderByGraph(String script, SwaggerSpec spec, OperationGraph graph) {
        String[] lines = script.split("\n", -1);
        List<Integer> starts = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            if (!SCENARIO.matcher(lines[i]).matches()) continue;
            int s = i;
            while (s > 0 && isHeadLine(lines[s - 1])) s--;
            starts.add(s);
        }
        if (starts.size() < 2) return script;

        Map<String, Integer> rank = rank(spec, graph);
        List<String> head = new ArrayList<>(List.of(lines).subList(0, starts.get(0)));
        record Block(List<String> lines, boolean delete, int rank, int index) {}
        List<Block> blocks = new ArrayList<>();
        for (int b = 0; b < starts.size(); b++) {
            int end = b + 1 < starts.size() ? starts.get(b + 1) : lines.length;
            List<String> body = new ArrayList<>(List.of(lines).subList(starts.get(b), end));
            while (!body.isEmpty() && body.get(body.size() - 1).isBlank()) body.remove(body.size() - 1);
            List<ScriptCalls.Call> calls = ScriptCalls.parse(String.join("\n", body));
            boolean delete = calls.stream().anyMatch(c -> "DELETE".equalsIgnoreCase(c.method()));
            int r = 0;
            if (!calls.isEmpty()) {
                ScriptCalls.Call last = calls.get(calls.size() - 1);
                SwaggerSpec.Endpoint ep = spec.matchEndpoint(last.method(), last.path());
                r = ep == null ? Integer.MAX_VALUE : rank.getOrDefault(ep.key, Integer.MAX_VALUE);
            }
            blocks.add(new Block(body, delete, r, b));
        }
        blocks.sort(Comparator.comparing(Block::delete).thenComparingInt(Block::rank).thenComparingInt(Block::index));

        while (!head.isEmpty() && head.get(head.size() - 1).isBlank()) head.remove(head.size() - 1);
        List<String> out = new ArrayList<>(head);
        int number = 1;
        for (Block b : blocks) {
            out.add("");
            for (String l : b.lines) {
                Matcher m = NUMBER_COMMENT.matcher(l);
                out.add(m.matches() ? m.group(1) + String.format("#%03d", number++) : l);
            }
        }
        return String.join("\n", out) + "\n";
    }

    /** ODG 的拓樸順序：a 需要 b 的值，b 就排在 a 前面。 */
    static Map<String, Integer> rank(SwaggerSpec spec, OperationGraph graph) {
        List<SwaggerSpec.Endpoint> remaining = new ArrayList<>(spec.endpoints());
        Map<String, Integer> out = new LinkedHashMap<>();
        Comparator<SwaggerSpec.Endpoint> byMethod = Comparator.comparingInt(e -> methodRank(e.method));
        while (!remaining.isEmpty()) {
            List<SwaggerSpec.Endpoint> ready = remaining.stream().filter(e -> graph == null || graph.sourcesOf(e.key).keySet().stream()
                    .allMatch(dep -> dep.equals(e.key) || out.containsKey(dep) || spec.endpoint(dep) == null)).sorted(byMethod).toList();
            SwaggerSpec.Endpoint next = ready.isEmpty() ? remaining.stream().min(byMethod).get() : ready.get(0);
            out.put(next.key, out.size());
            remaining.remove(next);
        }
        return out;
    }

    private static int methodRank(String method) {
        return switch (method.toUpperCase()) {
            case "POST" -> 0;
            case "GET" -> 1;
            case "PUT", "PATCH" -> 2;
            case "DELETE" -> 3;
            default -> 4;
        };
    }
}
