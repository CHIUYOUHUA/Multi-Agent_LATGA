package Karate.tools;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 步驟 9 的「合併」：把 B 線的參數表（ParamTable）填進 A 線骨架（Karate 腳本）。
 *
 * 做法：逐個 Scenario Outline 判斷它測的是哪個端點、哪個類別（正向 / 4xx / 5xx），
 *       到參數表找同端點同類別的列，用這些列「取代」該 Outline 的 Examples 表。
 *
 * 原則：
 *   ① 只改 Examples 表，不改任何步驟、斷言、Scenario 數量。
 *   ② 對不上、缺欄位、表裡沒有對應列的 Outline，原封不動保留（= 部分結果），並記錄在 notes。
 *   ③ 純字串處理，不依賴任何第三方套件，也不呼叫 LLM。
 */
public final class SkeletonMerger {

    private SkeletonMerger() {}

    public static final class MergeResult {
        public final String content;
        public final int outlinesTotal;
        public final int merged;
        public final int keptOriginal;
        /** 同端點、同類別、步驟完全相同而被移除的重複 Outline 數 */
        public final int removedDuplicates;
        public final List<String> notes;
        /** 參數表裡有、但骨架找不到對應 Outline 的「端點 + 類別」 */
        public final List<String> unusedGroups;

        MergeResult(String content, int outlinesTotal, int merged, int keptOriginal,
                    int removedDuplicates, List<String> notes, List<String> unusedGroups) {
            this.content = content;
            this.outlinesTotal = outlinesTotal;
            this.merged = merged;
            this.keptOriginal = keptOriginal;
            this.removedDuplicates = removedDuplicates;
            this.notes = notes;
            this.unusedGroups = unusedGroups;
        }
    }

    // ── 解析用的正規表示式 ──────────────────────────────────────────────────
    private static final int CI = Pattern.CASE_INSENSITIVE;
    private static final Pattern OUTLINE_START =
            Pattern.compile("^\\s*Scenario\\s+(Outline|Template)\\s*:.*", CI);
    private static final Pattern BLOCK_BREAK =
            Pattern.compile("^\\s*(Scenario(\\s+Outline|\\s+Template)?|Feature|Background|Rule)\\s*:.*", CI);
    private static final Pattern EXAMPLES =
            Pattern.compile("^\\s*(Examples|Scenarios)\\s*:.*", CI);
    private static final Pattern METHOD =
            Pattern.compile("^\\s*(?:Given|When|Then|And|But|\\*)\\s+method\\s+(\\w+)\\b.*", CI);
    private static final Pattern PATH =
            Pattern.compile("^\\s*(?:Given|When|Then|And|But|\\*)\\s+path\\s+(['\"])(.*?)\\1.*", CI);
    private static final Pattern MATCH_LIST =
            Pattern.compile("\\[([0-9,\\s]+)\\]\\s*contains\\s+responseStatus", CI);
    private static final Pattern STATUS_LINE =
            Pattern.compile("^\\s*(?:Then|And|But|\\*)\\s+status\\s+(\\d{3})\\b.*", CI);
    private static final Pattern PLACEHOLDER =
            Pattern.compile("<([A-Za-z_][A-Za-z0-9_.\\-]*)>");

    // ════════════════════════════════════════════════════════════════════════
    // 對外入口
    // ════════════════════════════════════════════════════════════════════════

    public static MergeResult merge(String skeleton, ParamTable table) {
        return merge(skeleton, table, null);
    }

    /**
     * @param spec 有給的話會把腳本補齊：Outline 缺的參數步驟補上、參數表有但骨架沒寫的類別補 Outline、
     *             Swagger 有但腳本沒有的端點也補上，目標是每個端點、每個參數欄位都測到。
     */
    public static MergeResult merge(String skeleton, ParamTable table, SwaggerSpec spec) {
        if (spec == null || table == null || skeleton == null || skeleton.isEmpty()) return mergeRows(skeleton, table, spec);

        // 放不進 '<x>' 寫法的列（null、注入字串、物件形狀）另外產生 Outline，其他照原本的方式合併
        ParamTable plain = new ParamTable();
        ParamTable typed = new ParamTable();
        for (TestRow r : table.rows()) {
            SwaggerSpec.Endpoint ep = spec.endpoint(r.endpointKey());
            (ep != null && RequestBody.needsTypedCells(ep, r.values()) ? typed : plain).add(r);
        }
        List<String> dropped = new ArrayList<>();
        MergeResult base = mergeRows(withoutGuessedValues(withoutGuessedDeletes(skeleton, typed, spec, dropped), plain, typed, spec, dropped), plain, spec);
        if (typed.isEmpty()) return withContent(base, base.notes, deletesLast(base.content), 0);

        List<String> notes = new ArrayList<>(base.notes);
        notes.addAll(dropped);
        StringBuilder content = new StringBuilder(base.content.stripTrailing());
        String eol = skeleton.contains("\r\n") ? "\r\n" : "\n";
        int added = 0;
        for (String key : typed.endpointKeys()) {
            for (String cls : new String[]{TestRow.POSITIVE, TestRow.NEG_4XX, TestRow.NEG_5XX, TestRow.NEG_ACCEPTED, TestRow.JUDGE}) {
                List<TestRow> rows = typed.find(key, cls);
                if (rows.isEmpty()) continue;
                content.append(eol).append(eol).append(String.join(eol, TypedOutline.build(spec, spec.endpoint(key), cls, rows)));
                notes.add("[新增] " + key + " / " + cls + "：特殊值和物件規則 " + rows.size() + " 列");
                added++;
            }
        }
        content.append(eol);
        return withContent(base, notes, deletesLast(content.toString()), added);
    }

    private static MergeResult withContent(MergeResult base, List<String> notes, String content, int added) {
        return new MergeResult(content, base.outlinesTotal + added, base.merged + added, base.keptOriginal,
                base.removedDuplicates, notes, base.unusedGroups);
    }

    /** 刪除資料的 Scenario 放最後：其他 Scenario 可能用到同樣的資料。區塊內的順序不變。 */
    private static String deletesLast(String content) {
        String eol = content.contains("\r\n") ? "\r\n" : "\n";
        String[] lines = content.split("\r?\n", -1);
        List<String> head = new ArrayList<>();
        List<List<String>> others = new ArrayList<>(), deletes = new ArrayList<>();
        List<String> block = head;
        List<String> pendingComments = new ArrayList<>();
        for (String line : lines) {
            String t = line.trim();
            if (BLOCK_BREAK.matcher(line).matches() && t.startsWith("Scenario")) {
                block = new ArrayList<>(pendingComments);
                pendingComments.clear();
                block.add(line);
                others.add(block);
            } else if (t.startsWith("#")) {
                pendingComments.add(line);
            } else {
                block.addAll(pendingComments);
                pendingComments.clear();
                block.add(line);
            }
        }
        block.addAll(pendingComments);
        for (List<String> b : new ArrayList<>(others)) {
            for (String line : b) {
                Matcher m = METHOD.matcher(line);
                if (m.matches()) {
                    if ("delete".equalsIgnoreCase(m.group(1))) {
                        others.remove(b);
                        deletes.add(b);
                    }
                    break;
                }
            }
        }
        List<String> out = new ArrayList<>(head);
        others.forEach(out::addAll);
        deletes.forEach(out::addAll);
        return String.join(eol, out);
    }

    /**
     * 參數表的列都放在特殊值 Outline 時，骨架裡的 Outline 沒有列可以填，留著就是 LLM 自己寫的、沒有經過規則和驗證的值。
     */
    private static String withoutGuessedValues(String skeleton, ParamTable plain, ParamTable typed, SwaggerSpec spec, List<String> notes) {
        if (skeleton == null || spec == null || typed.isEmpty()) return skeleton;
        String eol = skeleton.contains("\r\n") ? "\r\n" : "\n";
        String[] lines = skeleton.split("\r?\n", -1);
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < lines.length) {
            if (!OUTLINE_START.matcher(lines[i]).matches()) {
                out.add(lines[i++]);
                continue;
            }
            int end = i + 1;
            while (end < lines.length && !BLOCK_BREAK.matcher(lines[end]).matches()) end++;
            List<String> block = List.of(lines).subList(i, end);
            List<ScriptCalls.Call> calls = ScriptCalls.parse(String.join("\n", block));
            SwaggerSpec.Endpoint ep = calls.size() == 1 ? spec.matchEndpoint(calls.get(0).method(), calls.get(0).path()) : null;
            String text = String.join("\n", block);
            String cls = text.contains(StatusSets.POSITIVE_MATCH) ? TestRow.POSITIVE : text.contains(StatusSets.NEG_4XX_MATCH) ? TestRow.NEG_4XX : null;
            boolean guessed = ep != null && cls != null && plain.find(ep.key, cls).isEmpty()
                    && !(typed.find(ep.key, TestRow.POSITIVE).isEmpty() && typed.find(ep.key, TestRow.NEG_4XX).isEmpty()
                        && typed.find(ep.key, TestRow.JUDGE).isEmpty() && plain.find(ep.key, TestRow.JUDGE).isEmpty());
            if (guessed) notes.add("[移除] " + ep.key + " / " + cls + "：Outline 裡都是 LLM 寫的值，參數表的列放在特殊值 Outline");
            else out.addAll(block);
            i = end;
        }
        return String.join(eol, out);
    }

    /**
     * 正向 DELETE 已經確認可以先建立再刪除時，骨架裡用固定 id 的正向 DELETE Outline 要拿掉：
     * 那些 id 是 API 原本的資料或已經不存在的資料，刪了會破壞資料，也不能重複執行。
     */
    private static String withoutGuessedDeletes(String skeleton, ParamTable typed, SwaggerSpec spec, List<String> notes) {
        if (skeleton == null || spec == null) return skeleton;
        Set<String> selfCreating = new LinkedHashSet<>();
        for (TestRow r : typed.rows())
            if (TestRow.POSITIVE.equals(r.cls()) && r.values().containsKey(SpecialValues.FIXTURE)) selfCreating.add(r.endpointKey());
        if (selfCreating.isEmpty()) return skeleton;

        String eol = skeleton.contains("\r\n") ? "\r\n" : "\n";
        String[] lines = skeleton.split("\r?\n", -1);
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < lines.length) {
            if (!OUTLINE_START.matcher(lines[i]).matches()) {
                out.add(lines[i++]);
                continue;
            }
            int end = i + 1;
            while (end < lines.length && !BLOCK_BREAK.matcher(lines[end]).matches()) end++;
            List<String> block = List.of(lines).subList(i, end);
            List<ScriptCalls.Call> calls = ScriptCalls.parse(String.join("\n", block));
            SwaggerSpec.Endpoint ep = calls.size() == 1 ? spec.matchEndpoint(calls.get(0).method(), calls.get(0).path()) : null;
            if (ep != null && selfCreating.contains(ep.key) && String.join("\n", block).contains(StatusSets.POSITIVE_MATCH)) {
                notes.add("[移除] " + ep.key + "：用固定 id 的正向 Outline，改成先建立再刪除");
            } else {
                out.addAll(block);
            }
            i = end;
        }
        return String.join(eol, out);
    }

    private static MergeResult mergeRows(String skeleton, ParamTable table, SwaggerSpec spec) {
        List<String> notes = new ArrayList<>();
        if (skeleton == null || skeleton.isEmpty()) {
            return new MergeResult(skeleton == null ? "" : skeleton, 0, 0, 0, 0, notes, List.of());
        }
        if (table == null || table.isEmpty()) {
            notes.add("參數表是空的，骨架原封不動");
            return new MergeResult(skeleton, countOutlines(skeleton), 0, countOutlines(skeleton),
                    0, notes, List.of());
        }

        String eol = skeleton.contains("\r\n") ? "\r\n" : "\n";
        String[] lines = skeleton.split("\r?\n", -1);

        List<String> out = new ArrayList<>();
        Set<String> usedGroups = new LinkedHashSet<>();
        int total = 0, merged = 0, kept = 0, removed = 0;
        Map<String, String[]> firstMerged = new LinkedHashMap<>();   // 組別 → {行號, 標題, 步驟簽名}
        Map<String, List<String>> templates = new LinkedHashMap<>();  // 端點 → 第一個合併成功的 Outline

        int i = 0;
        while (i < lines.length) {
            if (!OUTLINE_START.matcher(lines[i]).matches()) {
                out.add(lines[i]);
                i++;
                continue;
            }
            int end = i + 1;
            while (end < lines.length && !BLOCK_BREAK.matcher(lines[end]).matches()) end++;

            total++;
            List<String> block = new ArrayList<>();
            for (int k = i; k < end; k++) block.add(lines[k]);
            if (spec != null) block = alignOutlineInputs(block, table, spec, notes);

            BlockResult br = mergeOneOutline(block, i + 1, table, usedGroups, firstMerged, templates, notes, spec);
            out.addAll(br.lines);
            if (br.dropped) removed++;
            else if (br.merged) merged++;
            else kept++;
            i = end;
        }

        // 骨架只寫了正向、沒寫負向（或反過來）時，參數表的列不能就這樣丟掉：
        // 用同一個端點已合併的 Outline 當範本，換掉斷言和 Examples，補一個新的 Outline。
        List<String> unused = new ArrayList<>();
        for (String ep : table.endpointKeys()) {
            for (String cls : new String[]{TestRow.POSITIVE, TestRow.NEG_4XX, TestRow.NEG_5XX, TestRow.NEG_ACCEPTED, TestRow.JUDGE}) {
                if (table.find(ep, cls).isEmpty() || usedGroups.contains(ep + "|" + cls)) continue;
                List<String> added = cloneOutline(templates.get(ep), ep, cls, table, notes, spec);
                if (added == null && spec != null) added = generateOutline(spec.endpoint(ep), cls, table, notes);
                if (added == null) {
                    unused.add(ep + " / " + cls);
                    continue;
                }
                while (!out.isEmpty() && out.get(out.size() - 1).isBlank()) out.remove(out.size() - 1);
                out.add("");
                out.addAll(added);
                usedGroups.add(ep + "|" + cls);
                total++;
                merged++;
            }
        }

        // 沒有參數的端點：腳本裡沒有就補一個正向 Scenario
        if (spec != null) {
            List<ScriptCalls.Call> calls = ScriptCalls.parse(String.join("\n", out));
            Set<String> present = new LinkedHashSet<>();
            for (ScriptCalls.Call c : calls) {
                SwaggerSpec.Endpoint e = spec.matchEndpoint(c.method(), c.path());
                if (e != null) present.add(e.key);
            }
            for (SwaggerSpec.Endpoint e : spec.endpoints()) {
                if (present.contains(e.key) || !table.find(e.key, TestRow.POSITIVE).isEmpty()
                        || !ParamRowValidator.rowParams(e).isEmpty()) continue;
                while (!out.isEmpty() && out.get(out.size() - 1).isBlank()) out.remove(out.size() - 1);
                out.add("");
                out.add("  Scenario: " + e.key + " - POSITIVE");
                out.add("    Given path '" + e.path + "'");
                out.add("    When method " + e.method.toLowerCase());
                out.add("    Then " + StatusSets.POSITIVE_MATCH);
                merged++;
                notes.add("[新增] " + e.key + "：腳本沒有這個端點，補一個正向 Scenario");
            }
        }

        return new MergeResult(String.join(eol, out), total, merged, kept, removed, notes, unused);
    }

    // ════════════════════════════════════════════════════════════════════════
    // 依 Swagger 補齊參數欄位
    // ════════════════════════════════════════════════════════════════════════

    /** param / header / request 步驟；body 型別是數字或布林時不加引號，送出去才是正確的 JSON 型別。 */
    private static List<String> inputSteps(List<SwaggerConstraintAnalyzer.ParamConstraint> params, String indent) {
        List<String> steps = new ArrayList<>();
        List<String> fields = new ArrayList<>();
        for (SwaggerConstraintAnalyzer.ParamConstraint p : params) {
            if ("query".equals(p.in)) steps.add(indent + "And param " + p.name + " = '<" + p.name + ">'");
            else if ("header".equals(p.in)) steps.add(indent + "And header " + p.name + " = '<" + p.name + ">'");
            else if ("body".equals(p.in)) {
                String v = isBareJson(p) ? "<" + p.name + ">" : "\"<" + p.name + ">\"";
                fields.add("\"" + p.name + "\": " + (p.array ? "[" + v + "]" : v));
            }
        }
        if (!fields.isEmpty()) steps.add(indent + "And request { " + String.join(", ", fields) + " }");
        return steps;
    }

    private static boolean isBareJson(SwaggerConstraintAnalyzer.ParamConstraint p) {
        return "integer".equals(p.type) || "number".equals(p.type) || "boolean".equals(p.type);
    }

    /**
     * 參數表有這個端點時，讓 Outline 的步驟涵蓋所有參數：路徑換成 Swagger 的參數名、缺的 param / header 補上、
     * body 欄位不齊就重寫整個 request。之後合併才會把每個參數都填進 Examples。
     */
    private static List<String> alignOutlineInputs(List<String> block, ParamTable table, SwaggerSpec spec, List<String> notes) {
        int examplesIdx = -1;
        for (int k = 1; k < block.size() && examplesIdx < 0; k++)
            if (!block.get(k).trim().startsWith("#") && EXAMPLES.matcher(block.get(k)).matches()) examplesIdx = k;
        Call target = targetCall(block);
        if (examplesIdx < 0 || target == null) return block;
        int methodIdx = target.methodIdx(), pathIdx = target.pathIdx(), callStart = target.start();
        String method = target.method(), path = target.path();
        SwaggerSpec.Endpoint ep = spec.matchEndpoint(method, path);
        if (ep == null || table.find(ep.key, TestRow.POSITIVE).isEmpty() && table.find(ep.key, TestRow.NEG_4XX).isEmpty()) return block;

        List<String> out = new ArrayList<>(block);

        // 路徑：參數名統一成 Swagger 的（骨架可能寫 <id>，Swagger 是 {petId}）
        List<String> scriptSegs = new ArrayList<>();
        for (String seg : path.split("/")) if (!seg.isEmpty()) scriptSegs.add(seg);
        int specSize = segments(ep.path).size();
        String prefix = scriptSegs.size() > specSize
                ? "/" + String.join("/", scriptSegs.subList(0, scriptSegs.size() - specSize)) : "";
        String template = prefix + ep.path.replaceAll("\\{([^}]+)}", "<$1>");
        Matcher pm = PATH.matcher(out.get(pathIdx));
        if (pm.matches()) out.set(pathIdx, out.get(pathIdx).replace(pm.group(1) + path + pm.group(1), "'" + template + "'"));

        List<String> have = collectPlaceholders(out, examplesIdx);
        Set<String> haveFuzzy = new LinkedHashSet<>();
        have.forEach(h -> haveFuzzy.add(fuzzy(h)));

        List<SwaggerConstraintAnalyzer.ParamConstraint> missing = new ArrayList<>();
        boolean bodyIncomplete = false;
        for (SwaggerConstraintAnalyzer.ParamConstraint p : ParamRowValidator.rowParams(ep)) {
            if ("path".equals(p.in) || haveFuzzy.contains(fuzzy(p.name))) continue;
            if ("body".equals(p.in)) bodyIncomplete = true;
            else missing.add(p);
        }
        // 骨架的 body 寫法（陣列、引號）可能和 HTTP 驗證送的不同：參數表有值時一律照 Swagger 重寫，兩邊才會送一樣的內容
        List<SwaggerConstraintAnalyzer.ParamConstraint> bodyParams = ParamRowValidator.rowParams(ep).stream().filter(p -> "body".equals(p.in)).toList();
        if (!bodyParams.isEmpty() && bodyParams.stream().noneMatch(p -> p.name.contains(".") || p.name.contains("[]"))) bodyIncomplete = true;
        if (bodyIncomplete) {
            for (SwaggerConstraintAnalyzer.ParamConstraint p : ParamRowValidator.rowParams(ep))
                if ("body".equals(p.in)) missing.add(p);
            for (int k = methodIdx - 1; k >= callStart; k--) {
                if (!out.get(k).trim().matches("(?:Given|When|Then|And|But|\\*)\\s+request\\b.*")) continue;
                int stop = k + 1;
                if (stop < out.size() && out.get(stop).trim().startsWith("\"\"\"")) {
                    stop++;
                    while (stop < out.size() && !out.get(stop).trim().startsWith("\"\"\"")) stop++;
                    stop++;
                }
                int removedLines = stop - k;
                for (int r = 0; r < removedLines; r++) out.remove(k);
                methodIdx -= removedLines;
                break;
            }
        }
        // 同名的步驟寫死值的話換掉，避免送兩次
        for (SwaggerConstraintAnalyzer.ParamConstraint p : missing) {
            if ("body".equals(p.in)) continue;
            String keyword = "query".equals(p.in) ? "param" : "header";
            for (int k = methodIdx - 1; k >= callStart; k--) {
                if (out.get(k).trim().matches("(?:Given|When|Then|And|But|\\*)\\s+" + keyword + "\\s+"
                        + Pattern.quote(p.name) + "\\s*=.*")) {
                    out.remove(k);
                    methodIdx--;
                }
            }
        }
        if (!missing.isEmpty()) {
            out.addAll(methodIdx, inputSteps(missing, leadingSpaces(out.get(methodIdx))));
            notes.add("[補齊] " + ep.key + "：Outline 補上參數步驟 " + missing.stream().map(p -> p.name).toList());
        }
        return out;
    }

    /** 骨架完全沒有這個端點 / 類別時，依 Swagger 產生 Outline。 */
    private static List<String> generateOutline(SwaggerSpec.Endpoint ep, String cls, ParamTable table, List<String> notes) {
        if (ep == null) return null;
        List<SwaggerConstraintAnalyzer.ParamConstraint> params = ParamRowValidator.rowParams(ep);
        List<String> placeholders = new ArrayList<>();
        params.forEach(p -> placeholders.add(p.name));
        Rows rows = buildRows(table.find(ep.key, cls), placeholders, ep);
        if (rows.rows.isEmpty()) return null;

        List<String> result = new ArrayList<>();
        if (TestRow.NEG_ACCEPTED.equals(cls)) result.add("  # API_SUSPECT: 這些值違反規則，但 API 實際回 2xx");
        result.add("  Scenario Outline: " + ep.key + " - " + cls);
        result.add("    Given path '" + ep.path.replaceAll("\\{([^}]+)}", "<$1>") + "'");
        result.addAll(inputSteps(params, "    "));
        result.add("    When method " + ep.method.toLowerCase());
        result.add("    Then " + StatusSets.matchForClass(cls));
        result.add("    Examples:");
        result.add("      | " + String.join(" | ", placeholders) + " |");
        for (List<String> row : rows.rows) result.add("      | " + String.join(" | ", row) + " |");
        notes.add("[新增] " + ep.key + " / " + cls + "：依 Swagger 新增 Outline，" + rows.rows.size() + " 列");
        return result;
    }

    /** 從範本 Outline 做出另一個類別的 Outline；範本沒有可替換的斷言或沒有可用的列時回傳 null。 */
    private static List<String> cloneOutline(List<String> template, String ep, String cls,
                                             ParamTable table, List<String> notes, SwaggerSpec spec) {
        if (template == null) return null;
        String match = StatusSets.matchForClass(cls);

        int examplesIdx = -1;
        for (int k = 1; k < template.size(); k++)
            if (EXAMPLES.matcher(template.get(k)).matches()) { examplesIdx = k; break; }
        if (examplesIdx < 0) return null;

        List<String> placeholders = collectPlaceholders(template, examplesIdx);
        Rows rows = buildRows(table.find(ep, cls), placeholders, spec == null ? null : spec.endpoint(ep));
        if (rows.rows.isEmpty()) return null;

        String firstLine = template.get(0);
        List<String> result = new ArrayList<>();
        if (TestRow.NEG_ACCEPTED.equals(cls))
            result.add(leadingSpaces(firstLine) + "# API_SUSPECT: 這些值違反規則，但 API 實際回 2xx");
        result.add(leadingSpaces(firstLine) + "Scenario Outline: " + ep + " - " + cls);
        boolean replaced = false;
        for (int k = 1; k < examplesIdx; k++) {
            String ln = template.get(k);
            String t = ln.trim();
            if (t.startsWith("#")) continue;
            if (MATCH_LIST.matcher(ln).find() || STATUS_LINE.matcher(ln).matches()) {
                result.add(leadingSpaces(ln) + "Then " + match);
                replaced = true;
            } else {
                result.add(ln);
            }
        }
        if (!replaced) return null;

        String exIndent = leadingSpaces(template.get(examplesIdx));
        result.add(exIndent + "Examples:");
        result.add(exIndent + "  | " + String.join(" | ", placeholders) + " |");
        for (List<String> row : rows.rows) result.add(exIndent + "  | " + String.join(" | ", row) + " |");
        notes.add("[新增] " + ep + " / " + cls + "：骨架沒有這個類別的 Outline，依同端點的範本新增，" + rows.rows.size() + " 列");
        return result;
    }

    /**
     * request 裡數字欄位寫成 { "age": <age> }，負向測試的 abc 代入後 JSON 就壞了。
     * 型別不符的值加雙引號，送出去才是「型別錯誤」的測試，不是腳本語法錯誤。
     */
    private static String jsonSafeCell(String cell, String placeholder, SwaggerSpec.Endpoint ep) {
        if (ep == null) return cell;
        SwaggerConstraintAnalyzer.ParamConstraint p = ep.param(placeholder);
        if (p == null || !"body".equals(p.in) || !isBareJson(p)) return cell;
        boolean fits = "boolean".equals(p.type) ? cell.matches("true|false") : cell.matches("-?\\d+(\\.\\d+)?");
        return fits ? cell : "\"" + cell + "\"";
    }

    private static final class Rows {
        final List<List<String>> rows = new ArrayList<>();
        final List<String> droppedWhy = new ArrayList<>();
        final List<String> missingNames = new ArrayList<>();
        int dropped;
    }

    /** 把參數表的列轉成 Examples 的儲存格（欄位順序 = placeholders）。缺欄位或放不進表格的列丟掉。 */
    private static Rows buildRows(List<TestRow> candidates, List<String> placeholders, SwaggerSpec.Endpoint ep) {
        Rows out = new Rows();
        Set<String> seen = new LinkedHashSet<>();
        for (TestRow r : candidates) {
            Map<String, String> byFuzzy = new LinkedHashMap<>();
            r.values().forEach((k, v) -> byFuzzy.putIfAbsent(fuzzy(k), v));
            List<String> cells = new ArrayList<>();
            boolean ok = true;
            for (String p : placeholders) {
                String v = byFuzzy.get(fuzzy(p));
                if (v == null) {
                    ok = false;
                    if (!out.missingNames.contains(p)) out.missingNames.add(p);
                    out.droppedWhy.add(r.values() + " 缺少 <" + p + ">");
                    break;
                }
                String cell = sanitizeCell(v);
                if (cell == null) {
                    ok = false;
                    out.droppedWhy.add(r.values() + " 的值含「|」，放不進表格");
                    break;
                }
                cells.add(jsonSafeCell(cell, p, ep));
            }
            if (!ok) { out.dropped++; continue; }
            if (seen.add(String.join("\u0001", cells))) out.rows.add(cells);
        }
        return out;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 單一 Scenario Outline
    // ════════════════════════════════════════════════════════════════════════

    private static final class BlockResult {
        final List<String> lines;
        final boolean merged;
        /** true = 這個 Outline 是重複的，已整段移除（lines 只剩它後面屬於下一個 Scenario 的註解/空行） */
        final boolean dropped;
        BlockResult(List<String> lines, boolean merged) { this(lines, merged, false); }
        BlockResult(List<String> lines, boolean merged, boolean dropped) {
            this.lines = lines; this.merged = merged; this.dropped = dropped;
        }
    }

    /** Outline 裡的一個請求：從上一個 method 之後，到這個 method 為止。 */
    private record Call(int start, int pathIdx, int methodIdx, String path, String method) {}

    private static List<Call> calls(List<String> block) {
        List<Call> out = new ArrayList<>();
        int start = 1, pathIdx = -1;
        String path = null;
        for (int k = 1; k < block.size(); k++) {
            String ln = block.get(k);
            if (ln.trim().startsWith("#")) continue;
            if (EXAMPLES.matcher(ln).matches()) break;
            Matcher m = PATH.matcher(ln);
            if (pathIdx < 0 && m.matches()) { pathIdx = k; path = m.group(2); }
            m = METHOD.matcher(ln);
            if (m.matches()) {
                out.add(new Call(start, pathIdx, k, path, m.group(1)));
                start = k + 1;
                pathIdx = -1;
                path = null;
            }
        }
        return out;
    }

    /**
     * 參數表要填進哪個請求。多步驟的 Outline（先登入再建立）前面的請求是準備動作，
     * 要填的是用到 <佔位符> 的那個；其他請求不能動。沒有可以填的請求回傳 null。
     */
    private static Call targetCall(List<String> block) {
        List<Call> all = calls(block);
        if (all.size() == 1) return all.get(0).pathIdx() < 0 ? null : all.get(0);
        for (Call c : all) {
            if (c.pathIdx() < 0) continue;
            for (int k = c.start(); k < c.methodIdx(); k++)
                if (!block.get(k).trim().startsWith("#") && PLACEHOLDER.matcher(block.get(k)).find()) return c;
        }
        return null;
    }

    private static BlockResult mergeOneOutline(List<String> block, int startLineNo, ParamTable table,
                                               Set<String> usedGroups, Map<String, String[]> firstMerged,
                                               Map<String, List<String>> templates, List<String> notes,
                                               SwaggerSpec spec) {
        String title = block.get(0).trim();
        String tag = "line " + startLineNo + " 「" + shorten(title, 50) + "」";

        // 1) 端點與類別
        String method = null, path = null;
        Set<Integer> codes = new LinkedHashSet<>();
        int examplesCount = 0, examplesIdx = -1;
        for (int k = 1; k < block.size(); k++) {
            String ln = block.get(k);
            String t = ln.trim();
            if (t.startsWith("#")) continue;
            if (EXAMPLES.matcher(ln).matches()) {
                examplesCount++;
                if (examplesIdx < 0) examplesIdx = k;
                continue;
            }
            Matcher m = METHOD.matcher(ln);
            if (method == null && m.matches()) method = m.group(1).toUpperCase();
            m = PATH.matcher(ln);
            if (path == null && m.matches()) path = m.group(2);
            m = MATCH_LIST.matcher(ln);
            while (m.find())
                for (String c : m.group(1).split(",")) {
                    String cc = c.trim();
                    if (!cc.isEmpty()) codes.add(Integer.parseInt(cc));
                }
            m = STATUS_LINE.matcher(ln);
            if (m.matches()) codes.add(Integer.parseInt(m.group(1)));
        }

        Call target = targetCall(block);
        if (target != null) {
            method = target.method().toUpperCase();
            path = target.path();
        }
        if (method == null || path == null) {
            notes.add("[保留] " + tag + "：找不到 method 或 path（可能不是單字串 path 寫法）");
            return new BlockResult(block, false);
        }
        String cls = classify(codes);
        if (cls == null) {
            notes.add("[保留] " + tag + "：斷言的狀態碼是 " + codes + "，無法判斷是正向 / 4xx / 5xx");
            return new BlockResult(block, false);
        }
        if (examplesCount != 1 || examplesIdx < 0) {
            notes.add("[保留] " + tag + "：Examples 區塊數量為 " + examplesCount + "，只處理剛好 1 個的情況");
            return new BlockResult(block, false);
        }

        // 2) 找參數表裡對應的端點
        String epKey = findTableEndpoint(table, method, path);
        if (epKey == null) {
            notes.add("[保留] " + tag + "：沒有放得進這個 Outline 的列（可能都放在「特殊值」Outline），保留 LLM 寫的值，端點 " + method + " " + path);
            return new BlockResult(block, false);
        }
        List<TestRow> candidates = table.find(epKey, cls);
        if (candidates.isEmpty()) {
            notes.add("[保留] " + tag + "：參數表有 " + epKey + "，但沒有 " + cls + " 的列");
            return new BlockResult(block, false);
        }

        // 同一個「端點 + 類別」前面已經有 Outline 被填入了：
        //   步驟完全相同 → 是重複的測試，整段移除（參數表的列已經全部放在前一個）
        //   步驟不同     → 不同的測試設定，保留它原本的 Examples
        String groupKey = epKey + "|" + cls;
        String signature = bodySignature(block, examplesIdx);
        String[] first = firstMerged.get(groupKey);
        if (first != null) {
            int tEnd = examplesIdx + 1;
            while (tEnd < block.size() && block.get(tEnd).trim().startsWith("|")) tEnd++;
            if (first[2].equals(signature)) {
                notes.add("[移除] " + tag + "：和 line " + first[0] + " 同端點、同類別、步驟完全相同，是重複的 Outline");
                return new BlockResult(new ArrayList<>(block.subList(tEnd, block.size())), false, true);
            }
            notes.add("[保留] " + tag + "：和 line " + first[0] + " 同一組（" + epKey + " / " + cls
                    + "）但步驟不同，保留它原本的 Examples");
            return new BlockResult(block, false);
        }

        // 3) 骨架用到哪些 <placeholder>（Examples 的欄位）
        List<String> placeholders = collectPlaceholders(block, examplesIdx);
        if (placeholders.isEmpty()) {
            notes.add("[保留] " + tag + "：步驟裡沒有 <參數> 佔位符，沒有東西可以填");
            return new BlockResult(block, false);
        }

        // 4) 每個佔位符對應到參數表的哪個參數名稱
        Rows built = buildRows(candidates, placeholders, spec == null ? null : spec.endpoint(epKey));
        List<List<String>> newRows = built.rows;
        int dropped = built.dropped;
        List<String> droppedWhy = built.droppedWhy;
        if (newRows.isEmpty()) {
            notes.add("[保留] " + tag + "：參數表的列都缺欄位 " + built.missingNames + "（參數名稱對不上骨架的佔位符）");
            return new BlockResult(block, false);
        }

        // 5) 重建 Examples 表
        int tableStart = examplesIdx + 1;
        int tableEnd = tableStart;
        while (tableEnd < block.size() && block.get(tableEnd).trim().startsWith("|")) tableEnd++;

        String indent = tableEnd > tableStart
                ? leadingSpaces(block.get(tableStart))
                : leadingSpaces(block.get(examplesIdx)) + "  ";

        List<String> result = new ArrayList<>(block.subList(0, tableStart));
        result.add(indent + "| " + String.join(" | ", placeholders) + " |");
        for (List<String> row : newRows) result.add(indent + "| " + String.join(" | ", row) + " |");
        result.addAll(block.subList(tableEnd, block.size()));

        usedGroups.add(epKey + "|" + cls);
        firstMerged.put(groupKey, new String[]{String.valueOf(startLineNo), title, signature});
        // 多步驟的 Outline 不能當範本：換斷言時會換到準備動作的斷言
        if (calls(block).size() == 1) templates.putIfAbsent(epKey, block);
        notes.add("[合併] " + tag + "：" + epKey + " / " + cls + " → " + newRows.size() + " 列"
                + (dropped > 0 ? "（丟掉 " + dropped + " 列：" + String.join("；", droppedWhy) + "）" : ""));
        return new BlockResult(result, true);
    }

    // ════════════════════════════════════════════════════════════════════════
    // 輔助
    // ════════════════════════════════════════════════════════════════════════

    /** Outline 的「步驟簽名」：標題之後、Examples 之前所有非註解、非空白的行（去頭尾空白）。 */
    static String bodySignature(List<String> block, int examplesIdx) {
        StringBuilder sb = new StringBuilder();
        for (int k = 1; k < examplesIdx; k++) {
            String t = block.get(k).trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            sb.append(t).append('\n');
        }
        return sb.toString();
    }

    /** 狀態碼 → 類別；混合或空的回傳 null。 */
    static String classify(Set<Integer> codes) {
        if (codes.isEmpty()) return null;
        boolean p = false, n4 = false, n5 = false;
        for (int c : codes) {
            if (c >= 200 && c < 300) p = true;
            else if (c >= 400 && c < 500) n4 = true;
            else if (c >= 500 && c < 600) n5 = true;
            else return null;
        }
        int kinds = (p ? 1 : 0) + (n4 ? 1 : 0) + (n5 ? 1 : 0);
        if (kinds != 1) return null;
        return p ? TestRow.POSITIVE : (n4 ? TestRow.NEG_4XX : TestRow.NEG_5XX);
    }

    /** 在參數表的端點中找出和 (method, path) 對得上的；骨架的 path 可以多一段前綴（例如 /api/v3）。 */
    static String findTableEndpoint(ParamTable table, String method, String scriptPath) {
        List<String> o = segments(scriptPath);
        String best = null;
        int bestOffset = Integer.MAX_VALUE;
        for (String key : table.endpointKeys()) {
            int sp = key.indexOf(' ');
            if (sp < 0) continue;
            if (!key.substring(0, sp).trim().equalsIgnoreCase(method)) continue;
            List<String> t = segments(key.substring(sp + 1));
            int offset = o.size() - t.size();
            if (offset < 0) continue;
            boolean same = true;
            for (int i = 0; i < t.size(); i++) {
                if (!o.get(offset + i).equalsIgnoreCase(t.get(i))) { same = false; break; }
            }
            if (same && offset < bestOffset) { best = key; bestOffset = offset; }
        }
        return best;
    }

    /** "/api/<id>/x.jpg?a=b" → ["api","{}","{}.jpg" ...]：佔位符一律換成 {}。 */
    static List<String> segments(String path) {
        String p = path == null ? "" : path.trim();
        int q = p.indexOf('?');
        if (q >= 0) p = p.substring(0, q);
        p = p.replaceAll("<[^>]*>", "{}").replaceAll("\\{[^}]*}", "{}");
        List<String> segs = new ArrayList<>();
        for (String s : p.split("/")) if (!s.isEmpty()) segs.add(s);
        return segs;
    }

    /** 收集 Outline 步驟裡的 <佔位符>（依出現順序、去重；不含標題與 Examples 表）。 */
    static List<String> collectPlaceholders(List<String> block, int examplesIdx) {
        Set<String> found = new LinkedHashSet<>();
        for (int k = 1; k < examplesIdx; k++) {
            String ln = block.get(k);
            if (ln.trim().startsWith("#")) continue;
            Matcher m = PLACEHOLDER.matcher(ln);
            while (m.find()) found.add(m.group(1));
        }
        return new ArrayList<>(found);
    }

    /** 比對參數名稱用：全部轉小寫、去掉非英數字（itemId / item_id / ItemID 視為相同）。 */
    static String fuzzy(String name) {
        return name == null ? "" : name.toLowerCase().replaceAll("[^a-z0-9]", "");
    }

    /** 值放進 Examples 儲存格前的檢查；不能放的回傳 null（整列丟掉）。 */
    static String sanitizeCell(String v) {
        if (v == null) return null;
        String s = v.replace("\r", " ").replace("\n", " ").trim();
        if (s.contains("|")) return null;
        return s;
    }

    private static String leadingSpaces(String s) {
        int i = 0;
        while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\t')) i++;
        return s.substring(0, i);
    }

    private static String shorten(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private static int countOutlines(String content) {
        int n = 0;
        for (String ln : content.split("\r?\n")) if (OUTLINE_START.matcher(ln).matches()) n++;
        return n;
    }
}