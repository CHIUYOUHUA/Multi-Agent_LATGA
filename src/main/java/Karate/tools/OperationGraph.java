package Karate.tools;

import FileChooser.MultiFileChooser.FileData;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 操作相依圖（ODG）：哪個操作需要的欄位，可以從哪個操作的回應取得。
 *
 * 邊的方向和 RestTestGen 相同：需要欄位的操作 → 輸出欄位的操作，標籤是正規化過的欄位名稱（例如 Quantiti）。
 * 相依是依欄位名稱推出來的，只能當挑測試資料的線索。檔案內容一律當資料，不當指令。
 */
public final class OperationGraph {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern DOT_NODE = Pattern.compile("(?m)^\\s*(\\w+)\\s*\\[\\s*label\\s*=\\s*\"([^\"]*)\"\\s*]");
    private static final Pattern DOT_EDGE = Pattern.compile("(?m)^\\s*(\\w+)\\s*->\\s*(\\w+)\\s*(?:\\[\\s*label\\s*=\\s*\"([^\"]*)\"\\s*])?");

    public static final OperationGraph EMPTY = new OperationGraph();

    /** 操作 → 它需要的值可以從哪些操作取得 → 欄位 */
    private final Map<String, Map<String, Set<String>>> sources = new LinkedHashMap<>();
    /** 操作 → 它的輸出被哪些操作需要 → 欄位 */
    private final Map<String, Map<String, Set<String>>> users = new LinkedHashMap<>();
    private int edges;

    private OperationGraph() {}

    public boolean isEmpty() { return edges == 0; }
    public int edgeCount()   { return edges; }

    public Map<String, Set<String>> sourcesOf(String operation) { return sources.getOrDefault(operation, Map.of()); }
    public Map<String, Set<String>> usersOf(String operation)   { return users.getOrDefault(operation, Map.of()); }

    /** 從使用者選的檔案找 ODG；沒有或解析不了回傳 EMPTY。ODG 是選填的，不能讓流程失敗。 */
    public static OperationGraph fromFiles(List<FileData> files) {
        if (files == null) return EMPTY;
        for (FileData f : files) {
            String name = f.getFileName().toLowerCase();
            String content = f.getContent();
            if (content == null || (!name.contains("odg") && !name.endsWith(".dot") && !looksLikeGraphJson(content))) continue;
            OperationGraph graph = parse(content);
            if (!graph.isEmpty()) return graph;
        }
        return EMPTY;
    }

    private static boolean looksLikeGraphJson(String content) {
        return content.contains("\"nodes\"") && content.contains("\"edges\"") && !content.contains("\"paths\"");
    }

    /** JSON（nodes / edges）或 DOT；解析不了回傳 EMPTY。 */
    public static OperationGraph parse(String content) {
        if (content == null || content.isBlank()) return EMPTY;
        OperationGraph graph = new OperationGraph();
        try {
            if (content.trim().startsWith("{")) graph.readJson(content);
            else graph.readDot(content);
        } catch (Exception e) {
            return EMPTY;
        }
        return graph.isEmpty() ? EMPTY : graph;
    }

    private void readJson(String content) throws Exception {
        JsonNode root = JSON.readTree(content);
        Map<String, String> labels = new LinkedHashMap<>();
        for (JsonNode n : root.path("nodes")) labels.put(n.path("id").asText(), n.path("label").asText());
        for (JsonNode e : root.path("edges"))
            add(labels.get(e.path("from").asText()), labels.get(e.path("to").asText()), e.path("label").asText(""));
    }

    private void readDot(String content) {
        Map<String, String> labels = new LinkedHashMap<>();
        Matcher node = DOT_NODE.matcher(content);
        while (node.find()) labels.put(node.group(1), node.group(2));
        Matcher edge = DOT_EDGE.matcher(content);
        while (edge.find()) add(labels.get(edge.group(1)), labels.get(edge.group(2)), edge.group(3) == null ? "" : edge.group(3));
    }

    private void add(String needs, String gives, String field) {
        if (needs == null || gives == null || needs.equals(gives)) return;
        sources.computeIfAbsent(needs, k -> new LinkedHashMap<>()).computeIfAbsent(gives, k -> new LinkedHashSet<>()).add(field);
        users.computeIfAbsent(gives, k -> new LinkedHashMap<>()).computeIfAbsent(needs, k -> new LinkedHashSet<>()).add(field);
        edges++;
    }
}
