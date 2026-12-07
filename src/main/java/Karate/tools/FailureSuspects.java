package Karate.tools;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 跑完測試後，比對同一個 Scenario Outline 裡失敗的列和通過的列，列出可疑的值。
 * Pairwise 的列一次換好幾個值，一列失敗看不出是哪個值；但同一個值通常出現在好幾列，比對就找得到：
 *   單一值：只出現在失敗的列、通過的列都沒有 → 例如 8 列失敗都有 grade=4，通過的列都沒有
 *          只出現在一列的值，那一列要只有它一個是獨有的才算；好幾個值都只出現這一次，就說看不出是哪一個
 *   兩個值：每個值單獨都出現在通過的列，但兩個一起只出現在失敗的列 → 例如 credits=4 和 capacity=200
 *   找不到：只有一列失敗、可能的兩值組合不只一組 → 要把這一列拆開重送才知道
 * 只用執行結果，不再送請求。
 *
 * 指令：java Karate.tools.FailureSuspects [karate-reports 資料夾，預設 target/karate-reports]
 */
public final class FailureSuspects {

    private FailureSuspects() {}

    /** 並列最多的兩值組合超過這個數量，就當成找不到（列太多對人沒有幫助） */
    private static final int MAX_TIED = 3;

    /** 一個 Examples 列：group 是它屬於哪個 Outline，values 是欄位 → 值 */
    public record Row(String group, Map<String, String> values, boolean failed) {}

    /**
     * 用 Outline 名稱和預期的狀態碼分組（執行紀錄沒有 Outline 的位置）。LATGA 的名稱通常有端點和類別，例如 POST /api/courses - POSITIVE；
     * 萬一兩個 Outline 同名又預期一樣，會合在一起比對。讀 karate-reports 的 {@link #fromKarateReports} 用 sectionIndex 分開，沒有這個問題。
     */
    public static List<Row> fromRecords(List<KarateExecutor.ScenarioRecord> records) {
        List<Row> rows = new ArrayList<>();
        if (records == null) return rows;
        for (KarateExecutor.ScenarioRecord r : records) {
            if (r.isSkipped() || !r.isOutlineExample() || r.getExampleData() == null) continue;
            String expect = r.getAssertedStatusCodes() == null || r.getAssertedStatusCodes().isEmpty() ? "" : " " + r.getAssertedStatusCodes();
            rows.add(new Row(r.getName() + expect, text(r.getExampleData()), !r.isPassed()));
        }
        return rows;
    }

    /** 讀 Karate 輸出的 *.karate-json.txt（命令列或 IntelliJ 跑完後在 target/karate-reports） */
    public static List<Row> fromKarateReports(Path dir) throws IOException {
        List<Row> rows = new ArrayList<>();
        ObjectMapper json = new ObjectMapper();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path f : files.filter(p -> p.getFileName().toString().endsWith(".karate-json.txt")).sorted().toList()) {
                JsonNode feature = json.readTree(Files.readString(f, StandardCharsets.UTF_8));
                String featureName = feature.path("name").asText(f.getFileName().toString());
                for (JsonNode s : feature.path("scenarioResults")) {
                    JsonNode data = s.get("exampleData");
                    if (data == null || !data.isObject()) continue;
                    Map<String, String> values = text(json.convertValue(data, new TypeReference<Map<String, Object>>() {}));
                    String group = featureName + " / " + s.path("name").asText() + " #" + s.path("sectionIndex").asInt();
                    rows.add(new Row(group, values, s.path("failed").asBoolean(false)));
                }
            }
        }
        return rows;
    }

    /** 每個有失敗列的 Outline 一段說明；沒有失敗就是空的 */
    public static List<String> analyze(List<Row> rows) {
        Map<String, List<Row>> groups = new LinkedHashMap<>();
        for (Row r : rows) groups.computeIfAbsent(r.group(), k -> new ArrayList<>()).add(r);
        List<String> out = new ArrayList<>();
        groups.forEach((group, list) -> out.addAll(analyzeGroup(group, list)));
        return out;
    }

    private static List<String> analyzeGroup(String group, List<Row> rows) {
        List<Set<String>> failed = new ArrayList<>(), passed = new ArrayList<>();
        for (Row r : rows) (r.failed() ? failed : passed).add(items(r.values()));
        List<String> out = new ArrayList<>();
        if (failed.isEmpty()) return out;
        out.add(group + "：" + failed.size() + " 列失敗、" + passed.size() + " 列通過");
        if (passed.isEmpty()) {
            out.add("  全部失敗，沒有通過的列可以比對（可能是端點本身或資料狀態的問題）");
            return out;
        }

        // 單一值：通過的列都沒有
        Set<String> passedValues = new LinkedHashSet<>();
        passed.forEach(passedValues::addAll);
        Map<String, Integer> onlyFailed = new LinkedHashMap<>();
        for (Set<String> f : failed)
            for (String v : f) if (!passedValues.contains(v)) onlyFailed.merge(v, 1, Integer::sum);
        // 出現在 2 列以上的先報：同一個值讓好幾列都失敗，才是有根據的原因
        Map<String, Integer> singles = new LinkedHashMap<>();
        onlyFailed.forEach((v, n) -> { if (n >= 2) singles.put(v, n); });
        // 其他失敗的列：只有一個值是這一列獨有的，就是它；好幾個值都只出現這一次，看不出是哪一個，不全部列成原因
        int ambiguous = 0;
        List<String> ambiguousExamples = new ArrayList<>();
        for (Set<String> f : failed) {
            if (f.stream().anyMatch(singles::containsKey)) continue;
            List<String> own = f.stream().filter(onlyFailed::containsKey).toList();
            if (own.size() == 1) singles.merge(own.get(0), 1, Integer::sum);
            else if (own.size() > 1) {
                ambiguous++;
                if (ambiguousExamples.size() < MAX_TIED) ambiguousExamples.add(String.join("、", own.subList(0, Math.min(own.size(), MAX_TIED))) + (own.size() > MAX_TIED ? " 等 " + own.size() + " 個" : ""));
            }
        }
        singles.forEach((v, n) -> out.add("  單一值 " + v + "：出現在 " + n + " 列，全部失敗"));
        if (ambiguous > 0)
            out.add("  另外 " + ambiguous + " 列各有好幾個值只出現在這一列（例如 " + String.join("；", ambiguousExamples) + "），只失敗一次看不出是哪一個，要拆開重送才知道");

        // 兩個值：每個值都在通過的列出現過，但兩個一起沒有（有獨有的值的列，原因已經在上面）
        List<Set<String>> unexplained = failed.stream().filter(f -> f.stream().noneMatch(onlyFailed::containsKey)).toList();
        Set<String> passedPairs = new LinkedHashSet<>();
        for (Set<String> p : passed) passedPairs.addAll(pairs(p));
        List<Set<String>> candidates = new ArrayList<>();
        Map<String, Integer> pairCount = new LinkedHashMap<>();
        for (Set<String> f : unexplained) {
            Set<String> c = new LinkedHashSet<>(pairs(f));
            c.removeAll(passedPairs);
            candidates.add(c);
            c.forEach(p -> pairCount.merge(p, 1, Integer::sum));
        }
        // 每一列取出現次數最多的兩值組合；好幾組一樣多時（同一批列裡一起出現的值）都列出來，最多 MAX_TIED 組
        Map<String, Integer> reported = new LinkedHashMap<>();
        int unknown = 0;
        for (Set<String> c : candidates) {
            int best = c.stream().mapToInt(pairCount::get).max().orElse(0);
            List<String> top = c.stream().filter(p -> pairCount.get(p) == best).toList();
            if (best >= 2 && top.size() <= MAX_TIED) reported.put(String.join("、", top), best);
            else unknown++;
        }
        reported.forEach((p, n) -> out.add(p.contains("、")
                ? "  兩個值，可能是 " + p + " 其中一組：一起出現在 " + n + " 列，全部失敗"
                : "  兩個值 " + p + "：一起出現在 " + n + " 列，全部失敗"));
        if (unknown > 0)
            out.add("  另外 " + unknown + " 列找不到共同的原因：可能的值組合不只一組，或是三個以上的值、資料狀態，要拆開重送才知道");
        return out;
    }

    private static Set<String> items(Map<String, String> values) {
        Set<String> out = new LinkedHashSet<>();
        values.forEach((k, v) -> out.add(k + "=" + v));
        return out;
    }

    private static List<String> pairs(Set<String> items) {
        List<String> list = new ArrayList<>(items), out = new ArrayList<>();
        for (int i = 0; i < list.size(); i++)
            for (int j = i + 1; j < list.size(); j++) out.add(list.get(i) + "＋" + list.get(j));
        return out;
    }

    /** 整段 body 放在一格時（例如 reqBody），攤平成 birthDate、contact.address.city 這樣一欄一值，才看得出是哪個欄位 */
    private static Map<String, String> text(Map<String, Object> data) {
        Map<String, String> out = new LinkedHashMap<>();
        data.forEach((k, v) -> flatten(k, v, out));
        return out;
    }

    private static void flatten(String key, Object value, Map<String, String> out) {
        if (value instanceof Map<?, ?> m && !m.isEmpty()) {
            m.forEach((k, v) -> flatten(key + "." + k, v, out));
        } else if (value instanceof List<?> list && !list.isEmpty() && list.stream().allMatch(x -> x instanceof Map<?, ?>)) {
            // 物件陣列（例如 schedule）：每個欄位一個值，像 schedule[].endPeriod=10；好幾個元素的值用「,」接起來
            Map<String, String> parts = new LinkedHashMap<>();
            for (Object item : list) {
                Map<String, String> one = new LinkedHashMap<>();
                flatten(key + "[]", item, one);
                one.forEach((k, v) -> parts.merge(k, v, (a, b) -> a + "," + b));
            }
            out.putAll(parts);
        } else {
            out.put(key, String.valueOf(value));
        }
    }

    public static void main(String[] args) throws IOException {
        Path dir = Path.of(args.length > 0 ? args[0] : "target/karate-reports");
        List<String> lines = analyze(fromKarateReports(dir));
        if (lines.isEmpty()) System.out.println("沒有失敗的 Outline 列");
        lines.forEach(System.out::println);
    }
}
