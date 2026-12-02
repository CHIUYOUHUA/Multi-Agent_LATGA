package Karate.agent;

import Karate.tools.ParamDependencies;
import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;
import Karate.tools.SwaggerSpec;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 參數依賴的第 ③ 種線索：Agent 讀 Swagger 提出大小關係，程式檢查欄位、同一層、型別後才收
 * （ParamDependencies.fromAgent），之後和 ①② 一樣用真實請求確認。
 * 只問同一層有兩個以上可以比大小的欄位的端點，其他端點不會有大小關係，不用花 token。
 */
public final class DependencyAgent {

    public interface Assistant {
        String propose(String request);
    }

    /** @param asked 問了幾個端點；rejected 是 Agent 提出、程式沒有收的（寫進指標檔） */
    public record Result(List<ParamDependencies.Dependency> accepted, List<String> rejected, int asked) {}

    private static final ObjectMapper JSON = new ObjectMapper();
    private final Assistant assistant;

    public DependencyAgent(ChatModel model) {
        this(model == null ? null : AiServices.builder(Assistant.class).chatModel(model)
                .systemMessageProvider(id -> AgentPrompts.request(AgentPrompts.AGENT1_DEPENDENCY, "system")).build());
    }

    /** 測試用：直接給 Assistant。 */
    public DependencyAgent(Assistant assistant) {
        this.assistant = assistant;
    }

    public Result propose(SwaggerSpec spec) {
        List<ParamDependencies.Dependency> accepted = new ArrayList<>();
        List<String> rejected = new ArrayList<>();
        int asked = 0;
        if (assistant == null) return new Result(accepted, rejected, 0);
        for (SwaggerSpec.Endpoint ep : spec.endpoints()) {
            List<ParamConstraint> fields = ParamDependencies.candidates(ep);
            Map<String, Integer> perLevel = new LinkedHashMap<>();
            for (ParamConstraint p : fields) perLevel.merge(p.in + "|" + level(p), 1, Integer::sum);
            if (perLevel.values().stream().noneMatch(n -> n >= 2)) continue;
            asked++;
            List<String> proposals = new ArrayList<>();
            try {
                JsonNode n = JSON.readTree(ParamJson.extract(assistant.propose(request(ep, fields))));
                for (JsonNode d : n.path("dependencies")) proposals.add(d.asText());
            } catch (Exception e) {
                rejected.add(ep.key + "：Agent 的回覆不是 JSON（" + e.getMessage() + "）");
                continue;
            }
            List<ParamDependencies.Dependency> known = new ArrayList<>(ParamDependencies.find(ep));
            known.addAll(accepted);
            accepted.addAll(ParamDependencies.fromAgent(ep, proposals, known, rejected));
        }
        return new Result(accepted, rejected, asked);
    }

    private static String request(SwaggerSpec.Endpoint ep, List<ParamConstraint> fields) {
        StringBuilder list = new StringBuilder();
        for (ParamConstraint p : fields)
            list.append("- ").append(p.name).append("｜").append(p.in).append(" ").append(level(p).isEmpty() ? "最上層" : level(p))
                    .append("｜").append(p.type).append(p.format == null ? "" : " " + p.format)
                    .append("｜").append(p.description == null || p.description.isBlank() ? "（沒有說明）" : p.description).append("\n");
        StringBuilder desc = new StringBuilder();
        ep.descriptions.forEach((scope, text) -> desc.append("- ")
                .append(SwaggerSpec.Endpoint.OPERATION_SCOPE.equals(scope) ? "操作" : scope.isEmpty() ? "最上層物件" : scope)
                .append("：").append(text.replace("\n", " ")).append("\n"));
        return AgentPrompts.request(AgentPrompts.AGENT1_DEPENDENCY, "request", "endpoint", ep.key,
                "fields", list.toString().trim(), "descriptions", desc.length() == 0 ? "（沒有）" : desc.toString().trim());
    }

    private static String level(ParamConstraint p) {
        int dot = p.name.lastIndexOf('.');
        return dot < 0 ? "" : p.name.substring(0, dot);
    }
}
