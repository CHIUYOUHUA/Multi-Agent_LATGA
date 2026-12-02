package Karate;

import Karate.agent.AgentPrompts;
import Karate.agent.ParamAssistant;
import Karate.agent.ParamGraphTools;
import Karate.agent.ParamTools;
import Karate.tools.LogRouter;
import Karate.tools.OperationGraph;
import Karate.tools.ParamCandidateFinder;
import Karate.tools.ParamRowValidator;
import Karate.tools.ParamTable;
import Karate.tools.SwaggerConstraintAnalyzer;
import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;
import Karate.tools.SwaggerSpec;
import Karate.tools.TestRow;

import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent 1：等價劃分與邊界分析（B 線的 B4），用 LangChain4j 實作。
 *
 * 一次處理一個端點，每個端點一個獨立的工具實例和對話記憶：
 *   Agent 用工具（ParamTools）查 Swagger 約束、取得程式找到的候選值、問真實 API，
 *   需要時呼叫 LLM 產生值，判斷哪些值合理之後送出參數列；只有驗證通過的列才進參數表。
 *
 * 不靠 Agent 也能得到結果：Agent 失敗、沒設定模型、時間用完或列數不足時，
 * 由程式從候選值補齊。輸出只有 ParamTable，完全不看 A 線的腳本。
 */
public class ParamAgent {

    /** 每個有參數的端點，各類別的目標列數 */
    private static final int MIN_POSITIVE = 3;
    private static final int MIN_NEG_4XX  = 3;
    /** 一個端點最多呼叫幾次工具（避免 Agent 空轉） */
    private static final int MAX_TOOL_CALLS = 25;
    private static final int TOOL_CALLS_PER_PARAM = 5;
    private static final int MEMORY_MESSAGES = 60;
    /** Agent 階段的總時間上限；超過之後剩下的端點只用程式產生 */
    static final long AGENT_BUDGET_MS = 240_000;
    /** 端點多的時候平均每個端點至少能用這麼久，否則後面的端點完全沒有 Agent，實驗結果不能比較 */
    private static final long AGENT_MS_PER_ENDPOINT = 18_000;

    private static final String REQUEST = "agent1_request";

    private final ChatModel model;

    /** Agent 階段最多用多久；端點多就給多一點。 */
    static long budgetMs(int endpoints) {
        return Long.getLong("latga.agent.budgetMs", Math.max(AGENT_BUDGET_MS, endpoints * AGENT_MS_PER_ENDPOINT));
    }

    /** @param model LangChain4j 的模型；null = 不用 Agent，只用程式產生 */
    public ParamAgent(ChatModel model) {
        this.model = model;
    }

    /**
     * @param swaggerContent Swagger / OpenAPI 全文
     * @param strategies     SwaggerConstraintAnalyzer.decideStrategies 的結果（決定哪些端點要設計參數）
     * @param userRules      使用者問答後的規則（沒有就傳空字串）
     * @param realValues     從真實 API 取得的合法值說明（沒有就傳空字串）
     * @param customPrompt   使用者的附加指令（可為 null）
     */
    public ParamTable generate(String swaggerContent,
                               Map<String, SwaggerConstraintAnalyzer.EndpointStrategy> strategies,
                               String userRules, String realValues, String customPrompt) {
        return generate(swaggerContent, strategies, userRules, realValues, customPrompt, OperationGraph.EMPTY);
    }

    /** @param graph 操作相依圖；選填，Agent 只拿來挑資料和找線索，不影響預期 */
    public ParamTable generate(String swaggerContent,
                               Map<String, SwaggerConstraintAnalyzer.EndpointStrategy> strategies,
                               String userRules, String realValues, String customPrompt, OperationGraph graph) {
        ParamTable table = new ParamTable();
        if (strategies == null || strategies.isEmpty()) {
            System.out.println("  [Agent1] 沒有端點策略（Swagger 解析不到端點），參數表為空");
            return table;
        }
        SwaggerSpec spec = SwaggerSpec.parse(swaggerContent);

        List<SwaggerSpec.Endpoint> todo = new ArrayList<>();
        for (SwaggerConstraintAnalyzer.EndpointStrategy s : strategies.values()) {
            if (s.strategy == SwaggerConstraintAnalyzer.Strategy.NO_PARAMS) continue;
            SwaggerSpec.Endpoint ep = spec.endpoint(s.endpointKey);
            if (ep != null && !ParamRowValidator.rowParams(ep).isEmpty()) todo.add(ep);
        }
        System.out.println("  [Agent1] 端點 " + strategies.size() + " 個，其中 " + todo.size() + " 個有參數需要設計"
                + (model == null ? "（B 線 Agent 沒開，只用程式產生）" : ""));

        String rules = userRules == null ? "" : userRules;
        boolean hasUserRules = hasRealUserRules(rules);
        boolean allow5xx = userConfirmed5xx(rules);
        long deadline = System.currentTimeMillis() + budgetMs(spec.endpoints().size());
        int agentSkipped = 0;

        for (SwaggerSpec.Endpoint ep : todo) {
            if (Thread.currentThread().isInterrupted()) {
                System.out.println("  [Agent1] 被中斷，回傳目前的參數表");
                break;
            }
            ParamTools tools = new ParamTools(spec, ep, allow5xx, hasUserRules, MIN_POSITIVE, MIN_NEG_4XX);

            if (model != null && System.currentTimeMillis() < deadline) {
                runAgent(spec, ep, tools, rules, realValues, customPrompt, graph);
            } else if (model != null) {
                agentSkipped++;
            }
            int fromAgent = tools.rows().size();
            fillFromCandidates(ep, tools);

            System.out.println("  [Agent1] " + ep.key + "：Agent " + fromAgent + " 列，程式補 "
                    + (tools.rows().size() - fromAgent) + " 列，被驗證拒絕 " + tools.rejectedCount() + " 列");
            table.addAll(tools.rows());
            tools.declared().forEach(table::declare);
        }

        // Swagger 沒有列出參數的端點，不代表 API 真的沒有參數：讓 Agent 試探看看
        if (model != null) {
            for (SwaggerSpec.Endpoint ep : spec.endpoints()) {
                if (!ParamRowValidator.rowParams(ep).isEmpty() || "DELETE".equals(ep.method)
                        || System.currentTimeMillis() >= deadline || Thread.currentThread().isInterrupted()) continue;
                ParamTools tools = new ParamTools(spec, ep, allow5xx, hasUserRules, MIN_POSITIVE, MIN_NEG_4XX);
                runAgent(spec, ep, tools, rules, realValues, customPrompt, graph);
                tools.declared().forEach(table::declare);
            }
        }
        if (!table.declared().isEmpty())
            System.out.println("  [Agent1] Agent 提出 Swagger 以外的參數 " + table.declared().size() + " 個，等 HTTP 驗證確認");

        if (agentSkipped > 0)
            System.out.println("  [Agent1] ⚠ 時間上限到了，有 " + agentSkipped + " 個端點沒有 Agent，只用程式產生");
        System.out.println("  [Agent1] 參數表完成，共 " + table.size() + " 列");
        if (LogRouter.VERBOSE) System.out.print(table.summary());
        warnShortage(table, todo);
        return table;
    }

    // 問答的 prompt 固定含有 5xx、500 等字樣，不能用關鍵字判斷，要看 InteractiveValidator 留下的標記
    static boolean hasRealUserRules(String rules) {
        return rules != null && rules.contains(InteractiveValidator.MARKER_USER_ANSWERED);
    }

    static boolean userConfirmed5xx(String rules) {
        return rules != null && rules.contains(InteractiveValidator.MARKER_USER_CONFIRMED_5XX);
    }

    // ════════════════════════════════════════════════════════════════════════
    // Agent
    // ════════════════════════════════════════════════════════════════════════

    private void runAgent(SwaggerSpec spec, SwaggerSpec.Endpoint ep, ParamTools tools, String userRules,
                          String realValues, String customPrompt, OperationGraph graph) {
        try {
            // 沒有 ODG 就不註冊工具，Agent 看到的內容和沒有這個功能時一樣
            Object[] toolSets = graph.isEmpty() ? new Object[]{tools} : new Object[]{tools, new ParamGraphTools(spec, ep, graph)};
            ParamAssistant assistant = AiServices.builder(ParamAssistant.class)
                    .chatModel(model)
                    .systemMessageProvider(memoryId -> AgentPrompts.agent1System(!graph.isEmpty()))
                    .tools(toolSets)
                    .chatMemory(MessageWindowChatMemory.withMaxMessages(MEMORY_MESSAGES))
                    .maxSequentialToolsInvocations(Math.max(MAX_TOOL_CALLS, ParamRowValidator.rowParams(ep).size() * TOOL_CALLS_PER_PARAM))
                    .build();
            assistant.design(buildRequest(ep, userRules, realValues, customPrompt));
        } catch (Exception e) {
            System.out.println("  [Agent1] " + ep.key + " Agent 失敗，改由程式補齊："
                    + e.getClass().getSimpleName() + " - " + LogRouter.shorten(e.getMessage(), 100));
        }
    }

    private String buildRequest(SwaggerSpec.Endpoint ep, String userRules, String realValues, String customPrompt) {
        StringBuilder p = new StringBuilder(AgentPrompts.request(REQUEST, "task", "key", ep.key));
        if (!ep.summary.isBlank()) p.append(AgentPrompts.request(REQUEST, "summary", "summary", ep.summary));
        if (ParamRowValidator.rowParams(ep).isEmpty()) return p.append(AgentPrompts.request(REQUEST, "discover")).toString();
        p.append(AgentPrompts.request(REQUEST, "goal"));
        if (userRules != null && !userRules.isBlank()) p.append(AgentPrompts.request(REQUEST, "user_rules", "value", userRules.trim()));
        if (realValues != null && !realValues.isBlank()) p.append(AgentPrompts.request(REQUEST, "real_values", "value", realValues.trim()));
        if (customPrompt != null && !customPrompt.isBlank()) p.append(AgentPrompts.request(REQUEST, "custom", "value", customPrompt.trim()));
        return p.toString();
    }

    // ════════════════════════════════════════════════════════════════════════
    // 程式補齊
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 程式補齊：目標是「每個參數」都有等價類別和邊界值，不是湊滿端點的列數。
     * 一列只動一個參數，其他參數由驗證器補典型值；Agent 已經送過的列不會重複。
     */
    static void fillFromCandidates(SwaggerSpec.Endpoint ep, ParamTools tools) {
        for (ParamConstraint p : ParamRowValidator.rowParams(ep)) {
            fill(p, tools, TestRow.POSITIVE);
            fill(p, tools, TestRow.NEG_4XX);
        }
        for (Karate.tools.ObjectRules.Row r : Karate.tools.ObjectRules.rows(ep))
            tools.addFromProgram(r.cls(), r.values(), r.why());
    }

    private static void fill(ParamConstraint p, ParamTools tools, String cls) {
        int added = 0;
        for (ParamCandidateFinder.Candidate c : ParamCandidateFinder.forClass(p, cls)) {
            if (added >= ParamCandidateFinder.MAX_ROWS_PER_PARAM) return;
            // Agent 已經給了這一類的值（例如更像真實資料的正常值），程式不用再補一個
            if (tools.agentGave(p, cls) && (ParamCandidateFinder.NORMAL.equals(c.partition()) || ParamCandidateFinder.ABNORMAL.equals(c.partition()))) continue;
            Map<String, String> values = new LinkedHashMap<>();
            values.put(p.name, c.value());
            String violated = c.kind() == ParamCandidateFinder.Kind.NOT_FOUND_GUESS ? p.name + ": 資源不存在"
                    : c.kind() == ParamCandidateFinder.Kind.EXPECT_REJECT ? p.name + ": " + ParamCandidateFinder.TO_JUDGE + "，" + c.partition()
                    : c.partition();
            if (tools.addFromProgram(cls, values, violated)) added++;
        }
    }

    private void warnShortage(ParamTable table, List<SwaggerSpec.Endpoint> todo) {
        List<String> shortEndpoints = new ArrayList<>();
        for (SwaggerSpec.Endpoint ep : todo) {
            int pos = table.find(ep.key, TestRow.POSITIVE).size();
            int neg = table.find(ep.key, TestRow.NEG_4XX).size();
            if (pos < MIN_POSITIVE || neg < MIN_NEG_4XX)
                shortEndpoints.add(ep.key + "（POSITIVE=" + pos + "/" + MIN_POSITIVE + "，NEG_4XX=" + neg + "/" + MIN_NEG_4XX + "）");
        }
        if (shortEndpoints.isEmpty()) return;
        System.out.println("  [Agent1] " + shortEndpoints.size() + " 個端點的列數少於目標（常見原因：參數的合法值本來就不多）");
        if (LogRouter.VERBOSE) shortEndpoints.forEach(e -> System.out.println("    - " + e));
    }
}
