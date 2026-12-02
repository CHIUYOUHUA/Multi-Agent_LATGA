package Karate.tools;

import java.util.*;
import java.util.regex.*;

/**
 * OdgTopologicalSorter v1.0
 *
 * ════════════════════════════════════════════════════════════════════════════
 * 功能：解析 ODG JSON 的 edges，對操作做拓撲排序，得出合法的執行順序。
 *
 * 設計原則：
 *   - 這是純演算法，完全不涉及 LLM 或 RL —— 操作順序是確定性問題，不需要學習
 *   - ApiOperationExtractor.extractFromOdgJson() 目前只解析 nodes 的 label，
 *     完全沒有讀取 edges；這支類別負責把 edges 讀出來、排出順序
 *   - 偵測到循環依賴時拋出例外，不會靜默產生錯誤結果
 * ════════════════════════════════════════════════════════════════════════════
 */
public class OdgTopologicalSorter {

    public static class CyclicDependencyException extends RuntimeException {
        public final Set<String> unresolvedNodes;

        public CyclicDependencyException(Set<String> unresolvedNodes) {
            super("ODG 中偵測到循環依賴，無法排序的節點：" + unresolvedNodes);
            this.unresolvedNodes = unresolvedNodes;
        }
    }

    /**
     * edge 的資料結構：source 必須先於 target 執行
     */
    public static class Edge {
        public final String source;
        public final String target;

        public Edge(String source, String target) {
            this.source = source;
            this.target = target;
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 解析 ODG JSON 的 edges（補上 ApiOperationExtractor 目前沒做的部分）
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 從 ODG JSON 內容解析出所有的 edges。
     *
     * 假設 edges 陣列格式為：{"edges": [{"source": "opA", "target": "opB"}, ...]}
     * 如果你實際的欄位名稱不同（例如 "from"/"to" 而不是 "source"/"target"），
     * 把下面 SOURCE_KEYS / TARGET_KEYS 的候選欄位名稱加進去即可，不需要改邏輯。
     */
    private static final String[] SOURCE_KEYS = {"source", "from", "src"};
    private static final String[] TARGET_KEYS = {"target", "to", "dst"};

    public List<Edge> parseEdges(String odgJsonContent) {
        List<Edge> edges = new ArrayList<>();

        int edgesStart = -1;
        Matcher edgesM = Pattern.compile("\"edges\"\\s*:\\s*\\[").matcher(odgJsonContent);
        if (!edgesM.find()) return edges;
        edgesStart = edgesM.end();

        int depth = 1;
        int i = edgesStart;
        while (i < odgJsonContent.length() && depth > 0) {
            char c = odgJsonContent.charAt(i);
            if (c == '[') depth++;
            else if (c == ']') depth--;
            i++;
        }
        String edgesBlock = odgJsonContent.substring(edgesStart, Math.max(edgesStart, i - 1));

        // 逐個抓出 {...} 物件
        Matcher objM = Pattern.compile("\\{[^{}]*\\}").matcher(edgesBlock);
        while (objM.find()) {
            String obj = objM.group();
            String source = extractField(obj, SOURCE_KEYS);
            String target = extractField(obj, TARGET_KEYS);
            if (source != null && target != null) {
                edges.add(new Edge(source, target));
            }
        }

        return edges;
    }

    private String extractField(String jsonObj, String[] candidateKeys) {
        for (String key : candidateKeys) {
            Matcher m = Pattern.compile(
                    "\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]+)\"").matcher(jsonObj);
            if (m.find()) return m.group(1);
        }
        return null;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 拓撲排序（Kahn's algorithm）
    // ════════════════════════════════════════════════════════════════════════

    /**
     * @param allNodeIds 所有操作的 id 清單（來自 ApiOperationExtractor 已經解析出的 nodes）
     * @param edges      依賴關係（source 要先於 target）
     * @return 合法的執行順序
     * @throws CyclicDependencyException 如果偵測到循環依賴
     */
    public List<String> sort(List<String> allNodeIds, List<Edge> edges) {
        Map<String, Integer> inDegree = new LinkedHashMap<>();
        Map<String, List<String>> adjacency = new HashMap<>();

        for (String node : allNodeIds) {
            inDegree.put(node, 0);
            adjacency.put(node, new ArrayList<>());
        }

        for (Edge edge : edges) {
            if (!inDegree.containsKey(edge.source) || !inDegree.containsKey(edge.target)) {
                continue; // 跳過參照到不存在節點的 edge，避免整個排序失敗
            }
            adjacency.get(edge.source).add(edge.target);
            inDegree.merge(edge.target, 1, Integer::sum);
        }

        Deque<String> queue = new ArrayDeque<>();
        for (Map.Entry<String, Integer> entry : inDegree.entrySet()) {
            if (entry.getValue() == 0) queue.add(entry.getKey());
        }

        List<String> order = new ArrayList<>();
        while (!queue.isEmpty()) {
            String node = queue.poll();
            order.add(node);
            for (String neighbor : adjacency.get(node)) {
                int updated = inDegree.merge(neighbor, -1, Integer::sum);
                if (updated == 0) queue.add(neighbor);
            }
        }

        if (order.size() != allNodeIds.size()) {
            Set<String> unresolved = new LinkedHashSet<>(allNodeIds);
            unresolved.removeAll(order);
            throw new CyclicDependencyException(unresolved);
        }

        return order;
    }

    /**
     * 便利方法：直接從 ODG JSON 內容 + 節點清單，一次算出排序結果。
     * 遇到循環依賴時，捕捉例外並退回原始順序（同時印出警告），
     * 避免整個生成流程因為 ODG 資料問題而中斷。
     */
    public List<String> sortSafely(String odgJsonContent, List<String> allNodeIds) {
        try {
            List<Edge> edges = parseEdges(odgJsonContent);
            return sort(allNodeIds, edges);
        } catch (CyclicDependencyException e) {
            System.out.println("  ⚠️ " + e.getMessage() + "，退回原始順序");
            return new ArrayList<>(allNodeIds);
        }
    }
}
