package Karate.agent;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 修復的允許變動表：修復前後比對，只有被允許的內容可以改。
 * 違反就還原、回報需重判，避免「把斷言放寬」或「把出問題的參數拿掉」這種看起來修好、其實把問題蓋掉的修復。
 */
public final class RepairGuard {

    enum Allow {
        /** 可以移除被指定的 Scenario（路徑不在 Swagger） */
        REMOVE_TARGET,
        /** 可以把混合斷言拆成多個 Scenario */
        SPLIT_ASSERTION,
        /** 斷言的類別不對時，可以改成名稱表示的類別：正向 2xx、負向 4xx */
        STATUS_CLASS,
        /** 可以改 Feature 開頭和 Background */
        HEAD,
        /** 可以改 Examples 的值 */
        EXAMPLES,
        /** 可以補 Examples 缺的欄位，已有的值不能改（合併出錯） */
        ADD_COLUMNS,
        /** 可以換指定幾列的值，其他列不能動（參數問題） */
        TARGET_ROWS,
        /** 可以改 Given path（路徑問題） */
        PATH
    }

    private RepairGuard() {}

    /** 每個 Scenario 的狀態碼斷言都沒變：預期來自規則，不能依實際回應改。 */
    public static boolean sameExpectations(String before, String after) {
        Map<String, String> old = new HashMap<>();
        ScriptBlocks.parse(before).blocks().forEach(b -> old.put(b.name(), b.text()));
        for (ScriptBlocks.Block b : ScriptBlocks.parse(after).blocks()) {
            String text = old.get(b.name());
            if (text != null && !ScriptBlocks.statusCodes(text).equals(ScriptBlocks.statusCodes(b.text()))) return false;
        }
        return true;
    }

    /** A 線這個分類的修復，允許改什麼。 */
    static Set<Allow> allowedFor(String category) {
        return switch (category) {
            case "PATH" -> EnumSet.of(Allow.REMOVE_TARGET, Allow.PATH);
            case "ASSERTION" -> EnumSet.of(Allow.SPLIT_ASSERTION, Allow.STATUS_CLASS);
            case "STRUCTURE" -> EnumSet.of(Allow.HEAD, Allow.EXAMPLES);
            case "PLACEHOLDER" -> EnumSet.of(Allow.EXAMPLES);
            default -> EnumSet.noneOf(Allow.class);
        };
    }

    /** 合併線這個分類的修復，允許改什麼。 */
    static Set<Allow> allowedForMerged(String category) {
        return switch (category) {
            case "MERGE" -> EnumSet.of(Allow.ADD_COLUMNS);
            case "PARAM" -> EnumSet.of(Allow.TARGET_ROWS);
            default -> EnumSet.noneOf(Allow.class);
        };
    }

    static List<String> check(String before, String after, String target, Set<Allow> allowed) {
        return check(before, after, target, allowed, Set.of());
    }

    /**
     * @param rows 允許換值的列（Allow.TARGET_ROWS 才有用）
     * @return 違反的項目；空的代表都符合
     */
    static List<String> check(String before, String after, String target, Set<Allow> allowed, Set<Integer> rows) {
        if (ScriptFindings.WHOLE.equals(target)) return checkWhole(before, after);
        List<String> out = new ArrayList<>();
        ScriptBlocks.Parsed b = ScriptBlocks.parse(before), a = ScriptBlocks.parse(after);
        if (!allowed.contains(Allow.HEAD) && !squeeze(withoutComments(b.head())).equals(squeeze(withoutComments(a.head()))))
            out.add("Feature 或 Background 被改了");

        Map<String, String> oldBlocks = blocks(b), newBlocks = blocks(a);
        for (String name : oldBlocks.keySet()) {
            boolean isTarget = name.equals(target);
            if (!newBlocks.containsKey(name)) {
                if (!(isTarget && allowed.contains(Allow.REMOVE_TARGET))) out.add("Scenario 不見了：" + name);
            } else if (!isTarget && !squeeze(withoutComments(oldBlocks.get(name))).equals(squeeze(withoutComments(newBlocks.get(name))))) {
                out.add("改到了別的 Scenario：" + name);
            }
        }
        for (String name : newBlocks.keySet()) {
            if (oldBlocks.containsKey(name)) continue;
            boolean splitOfTarget = allowed.contains(Allow.SPLIT_ASSERTION) && target != null && name.startsWith(target);
            if (!splitOfTarget) out.add("多出不該有的 Scenario：" + name);
        }

        String oldText = oldBlocks.get(target), newText = newBlocks.get(target);
        if (oldText != null && newText != null) out.addAll(checkTarget(target, oldText, newText, allowed, rows));
        return out;
    }

    /** 修整份腳本：Scenario 名稱和數量、路徑、HTTP 方法、狀態碼斷言都不能變。 */
    private static List<String> checkWhole(String before, String after) {
        List<String> out = new ArrayList<>();
        Map<String, String> oldBlocks = blocks(ScriptBlocks.parse(before)), newBlocks = blocks(ScriptBlocks.parse(after));
        if (!oldBlocks.keySet().equals(newBlocks.keySet())) out.add("Scenario 的名稱或數量被改了");
        oldBlocks.forEach((name, text) -> {
            String now = newBlocks.get(name);
            if (now == null) return;
            if (!ScriptBlocks.paths(text).equals(ScriptBlocks.paths(now))) out.add("Given path 被改了：" + name);
            if (!ScriptBlocks.methods(text).equals(ScriptBlocks.methods(now))) out.add("HTTP 方法被改了：" + name);
            if (!ScriptBlocks.statusCodes(text).equals(ScriptBlocks.statusCodes(now))) out.add("狀態碼斷言被改了：" + name);
        });
        return out;
    }

    private static Map<String, String> blocks(ScriptBlocks.Parsed parsed) {
        Map<String, String> out = new HashMap<>();
        parsed.blocks().forEach(x -> out.put(x.name(), x.text()));
        return out;
    }

    private static List<String> checkTarget(String target, String oldText, String newText, Set<Allow> allowed, Set<Integer> rows) {
        List<String> out = new ArrayList<>();
        if (!allowed.contains(Allow.PATH) && !ScriptBlocks.paths(oldText).equals(ScriptBlocks.paths(newText))) out.add("Given path 被改了");
        if (!ScriptBlocks.methods(oldText).equals(ScriptBlocks.methods(newText))) out.add("HTTP 方法被改了");
        if (!examplesAllowed(oldText, newText, allowed, rows)) out.add("Examples 的值被改了");
        if (ScriptBlocks.assertionCount(newText) < ScriptBlocks.assertionCount(oldText)) out.add("斷言變少了");

        Set<String> missing = new java.util.LinkedHashSet<>(ScriptBlocks.requestItems(oldText));
        missing.removeAll(ScriptBlocks.requestItems(newText));
        if (!missing.isEmpty()) out.add("請求內容變少了：" + missing);

        Set<Integer> oldCodes = ScriptBlocks.statusCodes(oldText), newCodes = ScriptBlocks.statusCodes(newText);
        if (oldCodes.equals(newCodes)) return out;
        if (allowed.contains(Allow.STATUS_CLASS) && inExpectedClass(target, newCodes)) return out;
        if (!oldCodes.containsAll(newCodes)) {
            out.add("斷言被放寬：" + oldCodes + " → " + newCodes);
        } else if (!allowed.contains(Allow.SPLIT_ASSERTION)) {
            out.add("狀態碼斷言被改了：" + oldCodes + " → " + newCodes);
        }
        return out;
    }

    private static boolean inExpectedClass(String target, Set<Integer> codes) {
        int expected = ScriptFindings.expectedClass(target);
        return expected != 0 && !codes.isEmpty() && codes.stream().allMatch(c -> c / 100 == expected);
    }

    private static boolean examplesAllowed(String oldText, String newText, Set<Allow> allowed, Set<Integer> rows) {
        if (ScriptBlocks.exampleRows(oldText).equals(ScriptBlocks.exampleRows(newText)) || allowed.contains(Allow.EXAMPLES)) return true;
        ScriptBlocks.Table before = ScriptBlocks.table(oldText), after = ScriptBlocks.table(newText);
        if (before.rows().size() != after.rows().size()) return false;
        if (allowed.contains(Allow.ADD_COLUMNS) && onlyAddedColumns(before, after)) return true;
        return allowed.contains(Allow.TARGET_ROWS) && onlyTargetRows(before, after, rows);
    }

    private static boolean onlyAddedColumns(ScriptBlocks.Table before, ScriptBlocks.Table after) {
        if (!after.header().containsAll(before.header())) return false;
        for (int r = 0; r < before.rows().size(); r++)
            for (int c = 0; c < before.header().size(); c++) {
                int moved = after.header().indexOf(before.header().get(c));
                if (c >= before.rows().get(r).size() || moved >= after.rows().get(r).size()
                        || !before.rows().get(r).get(c).equals(after.rows().get(r).get(moved))) return false;
            }
        return true;
    }

    private static boolean onlyTargetRows(ScriptBlocks.Table before, ScriptBlocks.Table after, Set<Integer> rows) {
        if (!before.header().equals(after.header())) return false;
        for (int r = 0; r < before.rows().size(); r++)
            if (!rows.contains(r) && !before.rows().get(r).equals(after.rows().get(r))) return false;
        return true;
    }

    private static String withoutComments(String text) {
        StringBuilder sb = new StringBuilder();
        for (String line : text.split("\n")) if (!line.trim().startsWith("#")) sb.append(line).append('\n');
        return sb.toString();
    }

    private static String squeeze(String s) {
        return s.replaceAll("\\s+", "");
    }
}
