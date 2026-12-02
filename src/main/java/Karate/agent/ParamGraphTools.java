package Karate.agent;

import Karate.tools.OperationGraph;
import Karate.tools.SwaggerSpec;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import dev.langchain4j.agent.tool.Tool;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 有 ODG 時才註冊的工具：相依圖有上百條邊，放進 prompt 太大，Agent 只查目前端點的部分。
 *
 * 只回傳 Swagger 裡也有的端點和看起來像欄位名稱的標籤：ODG 的內容是資料，不能把任意文字傳給 Agent。
 * 這裡只提供線索，不影響正負向判斷；submitRows 的驗證和沒有 ODG 時一樣。
 */
public final class ParamGraphTools {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_RELATED = 20;
    private static final int MAX_FIELDS = 10;
    private static final String FIELD_NAME = "[\\w.\\-\\[\\]]{1,64}";

    private final SwaggerSpec spec;
    private final SwaggerSpec.Endpoint endpoint;
    private final OperationGraph graph;

    public ParamGraphTools(SwaggerSpec spec, SwaggerSpec.Endpoint endpoint, OperationGraph graph) {
        this.spec = spec;
        this.endpoint = endpoint;
        this.graph = graph;
    }

    @Tool("查目前端點在操作相依圖（ODG）裡的關係：valuesComeFrom 是它需要的欄位可以從哪些端點的回應取得，"
            + "valuesUsedBy 是它的輸出被哪些端點需要，realValueEndpoints 是可以交給 fetchRealValues 取得真實值的路徑。"
            + "相依是依欄位名稱推出來的線索，不一定正確，只能用來挑測試資料和找線索，不能改變正負向的判斷。")
    public String findDependencies() {
        ObjectNode out = JSON.createObjectNode();
        out.put("endpoint", endpoint.key);
        Set<String> realValuePaths = new LinkedHashSet<>();
        addRelated(out.putArray("valuesComeFrom"), graph.sourcesOf(endpoint.key), realValuePaths);
        addRelated(out.putArray("valuesUsedBy"), graph.usersOf(endpoint.key), null);
        ArrayNode paths = out.putArray("realValueEndpoints");
        realValuePaths.forEach(paths::add);
        return out.toString();
    }

    private void addRelated(ArrayNode target, Map<String, Set<String>> related, Set<String> realValuePaths) {
        for (Map.Entry<String, Set<String>> e : related.entrySet()) {
            if (target.size() >= MAX_RELATED) return;
            SwaggerSpec.Endpoint other = spec.endpoint(e.getKey());
            if (other == null) continue;
            ObjectNode row = target.addObject();
            row.put("endpoint", other.key);
            ArrayNode fields = row.putArray("fields");
            for (String field : e.getValue()) {
                if (fields.size() < MAX_FIELDS && field.matches(FIELD_NAME)) fields.add(field);
            }
            if (realValuePaths != null) addRealValuePath(other, realValuePaths);
        }
    }

    /** fetchRealValues 只能呼叫沒有路徑參數的 GET：GET /a/{id} 的值要從 GET /a 取得。 */
    private void addRealValuePath(SwaggerSpec.Endpoint other, Set<String> paths) {
        String collection = other.path.replaceAll("(/\\{[^/}]+})+$", "");
        if (collection.isEmpty() || collection.contains("{")) return;
        if (spec.endpoint("GET " + collection) != null) paths.add(collection);
    }
}
