package Karate.tools;

import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 測試案例分成重要、中等、次要三個等級。重要＝回歸測試（@regression），程式每改一次就重跑，
 * 所以同一件事只留一列。
 *
 * <p>MBCC 有好幾組基準列：每一列先找出它是從哪一組基準換出來的（和哪一組差最少個值，一樣少時算前面那組），
 * 再和那一組比。由上往下判斷，符合第一條就停：
 *   1. 回 5xx、預期拒絕卻成功、預期接受卻被拒絕（已經找到的問題）       → 重要，另外標 @known-issue
 *      （API 修好之前回歸測試一定失敗，可以用 --tags ~@known-issue 先排除）
 *      第二組以後的基準換出來、而且第一組換同樣的值時回一樣的狀態碼：同一個問題 → 中等 @known-issue，不進回歸集
 *   2. 端點沒有確認過的基準列（包括基準列的成功回應是快取給的）       → 次要，另外標 @unconfirmed，不放進回歸集
 *   3. 參數依賴的列（A=B、A 比 B 大一格）：已確認或說明有寫 → 重要；只靠命名或 Agent、API 沒擋 → 次要
 *   4. 第一組基準列                                                   → 重要（每個端點一列）
 *      第二組以後的基準列                                             → 中等，排在中等最前面
 *   5. 單一參數的邊界值（BVA）                                       → 中等
 *   6. 必填缺失、資源不存在                                          → 中等
 *   7. 正向的組合列（兩個以上的值和自己的基準列不同）                → 中等
 *   8. 其他合法類別、異常值、body 形狀                                → 次要
 * 同一個等級裡：第二組以後的基準列最前面，接著第一組換出來的列，再來第二組換出來的列；每一組裡邊界值在前。
 * 每個等級是 Outline 裡一個加標籤的 Examples 區塊，依重要、中等、次要排列。論文依據寫在 docs/精簡方法F新版.md。
 */
public final class CaseLevels {

    private CaseLevels() {}

    public enum Level {
        IMPORTANT("@important @regression"),
        KNOWN_ISSUE("@important @regression @known-issue"),
        MEDIUM("@medium"),
        /** 第二組以後的基準重測到第一組已經找到的同一個問題 */
        KNOWN_ISSUE_REPEAT("@medium @known-issue"),
        MINOR("@minor"),
        UNCONFIRMED("@minor @unconfirmed");

        public final String tags;

        Level(String tags) {
            this.tags = tags;
        }
    }

    /** @param counts 每個等級的列數（不在 Outline 裡的 Scenario 算一列） */
    public record Result(String content, Map<Level, Integer> counts) {}

    private static final Pattern SCENARIO = Pattern.compile("^(\\s*)Scenario( Outline)?:.*$");
    private static final Pattern EXAMPLES = Pattern.compile("^(\\s*)Examples:\\s*$");

    /** 只有一組基準列（BCC）時用。 */
    public static Result apply(String script, SwaggerSpec spec, ParamTable table, Map<String, Map<String, String>> bases,
                               List<KarateExecutor.ScenarioRecord> records) {
        return apply(script, spec, table, baseSets(bases, null), Set.of(), records);
    }

    /** 第一組基準列加上 MBCC 的其他基準列：端點 → 依順序的基準列。 */
    public static Map<String, List<Map<String, String>>> baseSets(Map<String, Map<String, String>> first,
                                                                 Map<String, List<Map<String, String>>> all) {
        Map<String, List<Map<String, String>>> out = new LinkedHashMap<>();
        if (first != null) first.forEach((k, v) -> out.put(k, new ArrayList<>(List.of(v))));
        if (all != null) all.forEach((k, v) -> {
            if (v == null || v.isEmpty()) return;
            if (!out.containsKey(k) || out.get(k).get(0).equals(v.get(0))) out.put(k, new ArrayList<>(v));
        });
        return out;
    }

    /**
     * @param table    B 線驗證完的參數表：認出依賴的列（source = dependency）
     * @param bases    端點 → 確認過的基準列（第一個是第一組，MBCC 的其他組接在後面）；沒有的端點是基準列未確認
     * @param cached   基準列的成功回應是快取給的端點，當成基準列未確認
     * @param records  最後一次真實執行的結果：認出已經找到問題的列
     */
    public static Result apply(String script, SwaggerSpec spec, ParamTable table, Map<String, List<Map<String, String>>> bases,
                               Set<String> cached, List<KarateExecutor.ScenarioRecord> records) {
        Map<Level, Integer> counts = new LinkedHashMap<>();
        for (Level l : Level.values()) counts.put(l, 0);
        if (script == null || spec == null) return new Result(script, counts);
        String eol = script.contains("\r\n") ? "\r\n" : "\n";
        String[] lines = script.split("\r?\n", -1);

        // 先找出每個 Scenario 的範圍，名稱只出現一次的 Outline 才用執行結果
        List<int[]> blocks = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) if (SCENARIO.matcher(lines[i]).matches()) blocks.add(new int[]{i, 0});
        for (int b = 0; b < blocks.size(); b++) blocks.get(b)[1] = b + 1 < blocks.size() ? startOf(lines, blocks.get(b + 1)[0]) : lines.length;
        Map<String, Integer> nameCount = new HashMap<>();
        for (int[] b : blocks) nameCount.merge(title(lines[b[0]]), 1, Integer::sum);
        Map<String, KarateExecutor.ScenarioRecord> byRow = new HashMap<>();
        if (records != null)
            for (KarateExecutor.ScenarioRecord r : records)
                if (!r.isSkipped() && r.isOutlineExample()) byRow.put(r.getName() + "#" + r.getExampleIndex(), r);

        List<String> out = new ArrayList<>();
        int cursor = 0;
        for (int[] b : blocks) {
            int start = b[0], end = b[1];
            int head = startOf(lines, start);
            for (; cursor < head; cursor++) out.add(lines[cursor]);
            List<String> block = new ArrayList<>(List.of(lines).subList(head, end));
            out.addAll(grade(block, start - head, spec, table, bases, cached == null ? Set.of() : cached, byRow, nameCount, counts));
            cursor = end;
        }
        for (; cursor < lines.length; cursor++) out.add(lines[cursor]);
        return new Result(String.join(eol, out), counts);
    }

    /** Scenario 前面的標籤和註解屬於它 */
    private static int startOf(String[] lines, int scenario) {
        int s = scenario;
        while (s > 0 && (lines[s - 1].trim().startsWith("#") || lines[s - 1].trim().startsWith("@"))) s--;
        return s;
    }

    private static String title(String line) {
        return line.replaceFirst("^\\s*Scenario( Outline)?:\\s*", "").trim();
    }

    private static List<String> grade(List<String> block, int scenarioAt, SwaggerSpec spec, ParamTable table,
                                      Map<String, List<Map<String, String>>> bases, Set<String> cached,
                                      Map<String, KarateExecutor.ScenarioRecord> byRow,
                                      Map<String, Integer> nameCount, Map<Level, Integer> counts) {
        String text = String.join("\n", block);
        List<ScriptCalls.Call> calls = ScriptCalls.parse(text);
        SwaggerSpec.Endpoint ep = calls.isEmpty() ? null : spec.matchEndpoint(calls.get(calls.size() - 1).method(), calls.get(calls.size() - 1).path());
        if (ep == null) return block;
        boolean negative = text.contains(StatusSets.NEG_4XX_MATCH) || text.contains(StatusSets.NEG_5XX_MATCH);
        boolean positive = text.contains(StatusSets.POSITIVE_MATCH);
        boolean finding = block.stream().anyMatch(l -> l.contains("API_BUG") || l.contains("API_SUSPECT"));
        List<Map<String, String>> baseList = bases == null ? null : bases.get(ep.key);
        if (baseList != null && baseList.isEmpty()) baseList = null;
        // DELETE 不會留基準列（正向列是先建立再刪除），不算未確認；基準列的成功回應是快取給的也算未確認
        boolean unconfirmed = (baseList == null && !ParamRowValidator.rowParams(ep).isEmpty() && !"DELETE".equals(ep.method))
                || cached.contains(ep.key);
        String scenarioLine = block.get(scenarioAt);
        String indent = scenarioLine.substring(0, scenarioLine.indexOf('S'));

        List<Integer> examples = new ArrayList<>();
        for (int i = scenarioAt; i < block.size(); i++) if (EXAMPLES.matcher(block.get(i)).matches()) examples.add(i);
        // 不是 Outline，或已經有好幾個 Examples 區塊：整個 Scenario 一個等級
        if (examples.size() != 1 || !scenarioLine.contains("Outline")) {
            if (block.stream().anyMatch(l -> l.trim().startsWith("@"))) return block;
            Level level = finding ? Level.KNOWN_ISSUE : unconfirmed ? Level.UNCONFIRMED : negative && !positive ? Level.MEDIUM : Level.IMPORTANT;
            counts.merge(level, 1, Integer::sum);
            List<String> out = new ArrayList<>(block);
            out.add(scenarioAt, indent + level.tags);
            return out;
        }

        int ex = examples.get(0);
        if (ex > 0 && block.get(ex - 1).trim().startsWith("@")) return block;    // 已經分過
        Matcher exm = EXAMPLES.matcher(block.get(ex));
        exm.matches();
        String exIndent = exm.group(1);
        int headerAt = ex + 1;
        if (headerAt >= block.size() || !block.get(headerAt).trim().startsWith("|")) return block;
        List<String> headers = cells(block.get(headerAt));
        int rowsEnd = headerAt + 1;
        while (rowsEnd < block.size() && block.get(rowsEnd).trim().startsWith("|")) rowsEnd++;

        String name = title(scenarioLine);
        boolean useRecords = nameCount.getOrDefault(name, 0) == 1;
        // 先找出每一列從哪一組基準換出來、換了哪些值、實際回什麼
        List<RowInfo> infos = new ArrayList<>();
        for (int r = headerAt + 1; r < rowsEnd; r++) {
            Map<String, String> values = decode(ep, headers, cells(block.get(r)));
            KarateExecutor.ScenarioRecord rec = useRecords ? byRow.get(name + "#" + (r - headerAt - 1)) : null;
            int[] baseIndex = {0};
            Map<String, String> diff = baseList == null ? null : nearest(ep, values, baseList, baseIndex);
            infos.add(new RowInfo(block.get(r), values, baseIndex[0], diff, rec == null ? null : rec.getActualStatus()));
        }
        // 第一組換出來、已經找到問題的列：換了什麼 → 實際狀態碼
        Map<String, Integer> firstFindings = new HashMap<>();
        for (RowInfo i : infos)
            if (i.baseIndex == 0 && i.diff != null && finding(i.status, positive, negative)) firstFindings.put(i.diff.toString(), i.status);

        Map<Level, List<int[]>> ranked = new LinkedHashMap<>();
        for (int k = 0; k < infos.size(); k++) {
            RowInfo i = infos.get(k);
            boolean[] boundary = {false};
            Level level = classify(ep, i, firstFindings, unconfirmed, positive, negative, table, boundary);
            counts.merge(level, 1, Integer::sum);
            boolean laterBase = i.baseIndex > 0 && i.diff != null && i.diff.isEmpty();
            int rank = laterBase ? 0 : 1 + i.baseIndex * 2 + (boundary[0] ? 0 : 1);
            ranked.computeIfAbsent(level, x -> new ArrayList<>()).add(new int[]{rank, k});
        }
        Map<Level, List<String>> byLevel = new LinkedHashMap<>();
        ranked.forEach((level, list) -> {
            list.sort(java.util.Comparator.comparingInt((int[] a) -> a[0]).thenComparingInt(a -> a[1]));
            List<String> rows = new ArrayList<>();
            for (int[] a : list) rows.add(infos.get(a[1]).row);
            byLevel.put(level, rows);
        });

        List<String> out = new ArrayList<>(block.subList(0, ex));
        for (Level level : Level.values()) {
            List<String> rows = byLevel.getOrDefault(level, List.of());
            if (rows.isEmpty()) continue;
            out.add(exIndent + level.tags);
            out.add(exIndent + "Examples:");
            out.add(block.get(headerAt));
            out.addAll(rows);
        }
        out.addAll(block.subList(rowsEnd, block.size()));
        return out;
    }

    /** Examples 的一列：從第 baseIndex 組基準換出來，diff 是和那組基準不同的值（沒有基準列時是 null）。 */
    private record RowInfo(String row, Map<String, String> values, int baseIndex, Map<String, String> diff, Integer status) {}

    /** 已經找到的問題：回 5xx、預期拒絕卻成功、預期接受卻被拒絕 */
    private static boolean finding(Integer status, boolean positive, boolean negative) {
        return status != null && (status >= 500 || (negative && !positive && status < 300) || (positive && !negative && status >= 400));
    }

    /** 和這一列差最少個值的基準列（一樣少時取前面那組），回傳不同的值，baseIndex[0] 放第幾組。 */
    static Map<String, String> nearest(SwaggerSpec.Endpoint ep, Map<String, String> values, List<Map<String, String>> bases, int[] baseIndex) {
        Map<String, String> best = null;
        for (int b = 0; b < bases.size(); b++) {
            Map<String, String> base = bases.get(b);
            Map<String, String> diff = new java.util.TreeMap<>();
            values.forEach((k, v) -> {
                ParamConstraint p = ep.param(k);
                if (p != null && !v.equals(base.getOrDefault(p.name, SpecialValues.MISSING))) diff.put(p.name, v);
            });
            if (best == null || diff.size() < best.size()) {
                best = diff;
                baseIndex[0] = b;
            }
        }
        return best;
    }

    private static Level classify(SwaggerSpec.Endpoint ep, RowInfo row, Map<String, Integer> firstFindings,
                                  boolean unconfirmed, boolean positive, boolean negative,
                                  ParamTable table, boolean[] boundary) {
        // 1. 已經找到的問題；第二組以後的基準重測到第一組的同一個問題，不進回歸集
        if (finding(row.status, positive, negative)) {
            boolean repeat = row.baseIndex > 0 && row.diff != null && !row.diff.isEmpty()
                    && row.status.equals(firstFindings.get(row.diff.toString()));
            return repeat ? Level.KNOWN_ISSUE_REPEAT : Level.KNOWN_ISSUE;
        }
        // 2. 基準列未確認
        if (unconfirmed) return Level.UNCONFIRMED;
        // 3. 參數依賴
        TestRow dep = dependencyRow(ep, row.values, table);
        if (dep != null) return TestRow.JUDGE.equals(dep.cls()) ? Level.MINOR : Level.IMPORTANT;
        // DELETE：正向是先建立再刪除（相當於基準列），負向是路徑參數錯誤或資源不存在
        if (row.diff == null) return negative && !positive ? Level.MEDIUM : Level.IMPORTANT;
        // 4. 基準列：第一組是回歸集，其他組放中等最前面
        Map<String, String> diff = row.diff;
        if (diff.isEmpty()) return row.baseIndex == 0 ? Level.IMPORTANT : Level.MEDIUM;
        // 7. 組合列：正向列才有意義（負向列多出來的不同是依賴調整，不是組合）
        if (diff.size() > 1) return positive && !negative ? Level.MEDIUM : Level.MINOR;
        // 5、6、8. 依換掉的那個值是哪一類
        Map.Entry<String, String> d = diff.entrySet().iterator().next();
        ParamConstraint p = ep.param(d.getKey());
        if (SpecialValues.MISSING.equals(d.getValue())) return p.required || p.requiredInParent ? Level.MEDIUM : Level.MINOR;
        for (ParamCandidateFinder.Candidate c : ParamCandidateFinder.find(p)) {
            if (!c.value().equals(d.getValue())) continue;
            if (c.partition().startsWith("BVA")) {
                boundary[0] = true;
                return Level.MEDIUM;
            }
            if (c.kind() == ParamCandidateFinder.Kind.NOT_FOUND_GUESS || c.partition().contains("必填")) return Level.MEDIUM;
        }
        if ("path".equals(p.in) && negative && !positive) return Level.MEDIUM;    // 不存在的資源（真實 id 以外的值）
        return Level.MINOR;
    }

    private static TestRow dependencyRow(SwaggerSpec.Endpoint ep, Map<String, String> values, ParamTable table) {
        if (table == null) return null;
        for (TestRow r : table.rows()) {
            if (!r.endpointKey().equals(ep.key) || !"dependency".equals(r.source()) || r.values().isEmpty()) continue;
            boolean all = true;
            for (Map.Entry<String, String> e : r.values().entrySet()) {
                if (!e.getValue().equals(values.get(e.getKey()))) {
                    all = false;
                    break;
                }
            }
            if (all) return r;
        }
        return null;
    }

    /** Examples 一列還原成「參數 → 值」：! 欄位用 TypedOutline 解開，一般欄位去掉引號。 */
    private static Map<String, String> decode(SwaggerSpec.Endpoint ep, List<String> headers, List<String> cells) {
        Map<String, String> out = new LinkedHashMap<>();
        for (int i = 0; i < Math.min(headers.size(), cells.size()); i++) {
            String h = headers.get(i);
            if (h.endsWith("!")) {
                out.putAll(TypedOutline.decodeCell(ep, h, cells.get(i)));
                continue;
            }
            ParamConstraint p = ep.param(h);
            if (p != null) out.put(p.name, cells.get(i).replaceAll("^\"|\"$", ""));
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
}
