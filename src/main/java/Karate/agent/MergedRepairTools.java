package Karate.agent;

import Karate.tools.ParamCandidateFinder;
import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;
import Karate.tools.SwaggerSpec;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** 合併線修復的工具：RepairGuard 在這裡不准改路徑、數量和 Background，會被還原的工具就不給。 */
final class MergedRepairTools {

    private final ScriptRepairTools tools;
    private final String target;
    private final SwaggerSpec spec;
    private final SwaggerSpec.Endpoint endpoint;
    private final Set<Integer> rows;
    /** 要修的是資料狀態（404 / 409）：可以把參照用的 id 換成 API 真實存在的資料，邊界值還是不能換 */
    private final boolean dataState;

    MergedRepairTools(ScriptRepairTools tools, String target, SwaggerSpec spec, String endpointKey, Set<Integer> rows) {
        this(tools, target, spec, endpointKey, rows, false);
    }

    MergedRepairTools(ScriptRepairTools tools, String target, SwaggerSpec spec, String endpointKey, Set<Integer> rows, boolean dataState) {
        this.tools = tools;
        this.target = target;
        this.spec = spec;
        this.endpoint = spec == null || endpointKey == null ? null : spec.endpoint(endpointKey);
        this.rows = rows;
        this.dataState = dataState;
    }

    /** 參照別的資料用的參數：路徑參數，或名稱是 id、xxxId、xxx_id（例如 productId、items[].productId）。 */
    static boolean isReference(ParamConstraint p) {
        if (p == null) return false;
        if ("path".equals(p.in)) return true;
        String last = p.name.replaceAll("^.*[.\\]]", "");
        return last.matches("(?i)id|.*_id|.*[a-z]Id");
    }

    @Tool("修正語法和格式：引號、縮排、Examples 表格對齊、重複步驟。")
    public String fixSyntax() {
        return tools.fixSyntax();
    }

    @Tool("把 param 和 header 裡沒加引號的佔位符補上引號。")
    public String quotePlaceholders() {
        return tools.quotePlaceholders();
    }

    @Tool("把 param 或 header 的值裡沒加引號的字補上引號（Karate 回報 xxx is not defined 時用）。")
    public String quoteBareWord(@P("沒加引號的字") String word) {
        String block = ScriptBlocks.get(tools.script(), target);
        if (block == null || word == null || word.isBlank()) return "quoteBareWord：找不到要修的內容";
        Pattern bare = Pattern.compile("^(.*\\b(?:param|header)\\s+[\\w\\-]+\\s*=\\s*)" + Pattern.quote(word.trim()) + "\\s*$");
        String[] lines = block.split("\n", -1);
        for (int i = 0; i < lines.length; i++) lines[i] = bare.matcher(lines[i]).replaceAll("$1'" + java.util.regex.Matcher.quoteReplacement(word.trim()) + "'");
        return tools.apply("quoteBareWord", ScriptBlocks.replace(tools.script(), target, String.join("\n", lines)));
    }

    @Tool("工具都修不好時才用：由你寫出修好的整個 Scenario 覆蓋上去。不能動名稱、Given path 和狀態碼斷言，改了會被還原。")
    public String replaceScenario(@P("修好的整個 Scenario，只有 Scenario 本身，不要 Markdown") String newScenario) {
        return tools.replaceScenario(newScenario);
    }

    @Tool("參數的問題才用：只換 Examples 指定列的一個值。工具會檢查是不是要修的列、值合不合規則。")
    public String replaceExampleValue(@P("Examples 的第幾列，從 0 開始") int rowIndex, @P("欄位名稱") String column, @P("新的值") String value) {
        if (!rows.contains(rowIndex)) return "replaceExampleValue：第 " + rowIndex + " 列不是要修的列，要修的是 " + rows;
        String block = ScriptBlocks.get(tools.script(), target);
        ScriptBlocks.Table table = block == null ? null : ScriptBlocks.table(block);
        if (table == null || rowIndex >= table.rows().size()) return "replaceExampleValue：找不到第 " + rowIndex + " 列";
        int c = table.header().indexOf(column);
        if (c < 0 || value == null) return "replaceExampleValue：欄位 " + column + " 不在 Examples 裡，欄位有 " + table.header();
        ParamConstraint p = endpoint == null ? null : endpoint.param(column);
        if (p != null) {
            String old = table.rows().get(rowIndex).get(c);
            if (isRuleValue(p, old) && !(dataState && isReference(p)))
                return "replaceExampleValue：" + old + " 是規則表算出來的值，被拒絕是測試找到的問題，不能換"
                        + (dataState ? "（資料狀態只能換參照用的 id）" : "");
            boolean positive = ScriptBlocks.statusCodes(block).stream().anyMatch(s -> s >= 200 && s < 300);
            String problem = p.validate(value);
            if (positive && problem != null) return "replaceExampleValue：" + value + " 不符合規則：" + problem;
            if (!positive && problem == null) return "replaceExampleValue：這一列要測錯誤的值，" + value + " 卻是合法的";
        } else if (endpoint != null && column.endsWith("!")) {
            // 整段 body 或 query 的 ! 欄位：一格裡有很多參數，逐一比對改了哪些，規則一樣
            String changed = typedCellProblem(column, table.rows().get(rowIndex).get(c), value,
                    ScriptBlocks.statusCodes(block).stream().anyMatch(s -> s >= 200 && s < 300));
            if (changed != null) return "replaceExampleValue：" + changed;
        }
        return tools.apply("replaceExampleValue", ScriptBlocks.replace(tools.script(), target, ScriptBlocks.withExampleValue(block, rowIndex, c, value)));
    }

    /** ! 欄位換值時，裡面每個被改到的參數都要符合 replaceExampleValue 的規則；沒問題回傳 null。 */
    private String typedCellProblem(String column, String oldCell, String newCell, boolean positive) {
        java.util.Map<String, String> before = Karate.tools.TypedOutline.decodeCell(endpoint, column, oldCell);
        java.util.Map<String, String> after = Karate.tools.TypedOutline.decodeCell(endpoint, column, newCell);
        if (after.isEmpty() && !before.isEmpty()) return "新的值讀不出參數，要是和原本同樣格式的 JSON";
        java.util.Set<String> names = new java.util.LinkedHashSet<>(before.keySet());
        names.addAll(after.keySet());
        for (String name : names) {
            String was = before.get(name), now = after.get(name);
            if (java.util.Objects.equals(was, now)) continue;
            ParamConstraint p = endpoint.param(name);
            if (p == null) continue;
            if (was != null && isRuleValue(p, was) && !(dataState && isReference(p)))
                return name + "=" + was + " 是規則表算出來的值，不能換" + (dataState ? "（資料狀態只能換參照用的 id）" : "");
            if (positive && now != null && p.validate(now) != null) return name + "=" + now + " 不符合規則：" + p.validate(now);
        }
        return null;
    }

    @Tool("合併出錯時才用：補上 Examples 缺的欄位，每一列都填同一個值。已有的欄位和值不會動。")
    public String addExampleColumn(@P("欄位名稱，要是步驟裡用到的佔位符") String column, @P("要填的值") String value) {
        String block = ScriptBlocks.get(tools.script(), target);
        if (block == null || column == null || value == null) return "addExampleColumn：找不到要修的內容";
        ScriptBlocks.Table table = ScriptBlocks.table(block);
        if (table.header().isEmpty()) return "addExampleColumn：這個 Scenario 沒有 Examples";
        if (table.header().contains(column)) return "addExampleColumn：欄位 " + column + " 已經存在";
        if (!ScriptBlocks.requestItems(block).contains("<" + column + ">")) return "addExampleColumn：步驟裡沒有用到 <" + column + ">";
        ParamConstraint p = endpoint == null ? null : endpoint.param(column);
        boolean positive = ScriptBlocks.statusCodes(block).stream().anyMatch(s -> s >= 200 && s < 300);
        if (p != null && positive && p.validate(value) != null) return "addExampleColumn：" + value + " 不符合規則：" + p.validate(value);
        return tools.apply("addExampleColumn", ScriptBlocks.replace(tools.script(), target, ScriptBlocks.withExampleColumn(block, column, value)));
    }

    /** 沒有模型時：缺的欄位用規則表的典型值補上。 */
    void addMissingColumns() {
        String block = ScriptBlocks.get(tools.script(), target);
        if (block == null || endpoint == null) return;
        for (String item : ScriptBlocks.requestItems(block)) {
            if (!item.startsWith("<")) continue;
            String column = item.substring(1, item.length() - 1);
            ParamConstraint p = endpoint.param(column);
            String typical = p == null ? null : ParamCandidateFinder.typical(p);
            if (typical != null) addExampleColumn(column, typical);
        }
    }

    @Tool("呼叫真實 API 沒有路徑參數的 GET 端點，取得回應裡真實存在的值（例如 id）。records 是每一筆資料的欄位，看得出 id 和其他欄位的對應（例如哪個商品庫存夠）。")
    public String fetchRealValues(@P("Swagger 裡的 GET 端點路徑，例如 /resources") String path) {
        return ParamTools.fetchRealValues(spec, path);
    }

    /** 這幾列的值是不是都是規則表算出來的。 */
    static boolean onlyRuleValues(String block, SwaggerSpec.Endpoint endpoint, Set<Integer> rows) {
        if (endpoint == null || block == null || rows.isEmpty()) return false;
        ScriptBlocks.Table table = ScriptBlocks.table(block);
        for (int r : rows) {
            if (r >= table.rows().size()) return false;
            List<String> cells = table.rows().get(r);
            for (int c = 0; c < Math.min(cells.size(), table.header().size()); c++) {
                ParamConstraint p = endpoint.param(table.header().get(c));
                if (p != null && !isRuleValue(p, cells.get(c))) return false;
            }
        }
        return true;
    }

    private static boolean isRuleValue(ParamConstraint p, String value) {
        String bare = value.replaceAll("^['\"]|['\"]$", "");
        return ParamCandidateFinder.find(p).stream().anyMatch(c -> c.value().equals(bare));
    }
}
