package Karate.agent;

import Karate.tools.ParamCandidateFinder;
import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;
import Karate.tools.SwaggerSpec;
import Karate.tools.TestRow;

import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 修復 Agent：修復建議直接交給 Agent，由它選工具修，工具由程式執行；工具都修不好才寫出修好的片段覆蓋上去。
 * 修完由 RepairGuard 比對，違反允許變動表就還原並回報需重判。
 *
 * 沒有模型或 Agent 失敗時，程式照建議工具修。
 */
public final class RepairAgent {

    private static final int MAX_TOOL_CALLS = 6;
    private static final int MEMORY_MESSAGES = 30;
    private static final String NEED_REJUDGE = "需重判";
    private static final Pattern BARE_WORD = Pattern.compile("\"?([A-Za-z_$][\\w$\\-]*)\"?\\s+is not defined");

    public interface Assistant {
        String repair(String request);
    }

    /** @param rows 參數線才有，其他線是 null */
    public record Result(String script, List<TestRow> rows, List<String> changes, boolean needsRejudge, String reason) {}

    private final ChatModel model;
    private final SwaggerSpec spec;

    public RepairAgent(ChatModel model, SwaggerSpec spec) {
        this.model = model;
        this.spec = spec;
    }

    private String ask(String prompt, String request, Object... tools) {
        if (model == null) return null;
        try {
            return AiServices.builder(Assistant.class).chatModel(model)
                    .systemMessageProvider(memoryId -> AgentPrompts.system(prompt)).tools(tools)
                    .chatMemory(MessageWindowChatMemory.withMaxMessages(MEMORY_MESSAGES))
                    .maxSequentialToolsInvocations(MAX_TOOL_CALLS).build()
                    .repair(request);
        } catch (Exception e) {
            return null;
        }
    }

    // ── A 線 ─────────────────────────────────────────────────────────

    public Result repairSkeleton(String script, String scenario, Verdict verdict) {
        ScriptRepairTools tools = new ScriptRepairTools(script, scenario, spec);
        String reply = ask(AgentPrompts.AGENT3_SKELETON, scriptRequest(script, scenario, verdict, Set.of()), tools);
        if (reply == null) applySuggested(tools, verdict);
        return guarded(script, tools, scenario, RepairGuard.allowedFor(verdict.category()), Set.of(), reply);
    }

    // ── 合併線 ───────────────────────────────────────────────────────

    public Result repairMerged(String script, Failure failure, Verdict verdict) {
        ScriptRepairTools tools = new ScriptRepairTools(script, failure.scenario(), spec);
        MergedRepairTools merged = new MergedRepairTools(tools, failure.scenario(), spec, failure.endpoint(), failure.rows(),
                ErrorJudgeAgent.isDataStateFailure(failure));
        String reply = ask(AgentPrompts.AGENT3_MERGED, scriptRequest(script, failure.scenario(), verdict, failure.rows()), merged);
        if (reply == null) {
            Matcher m = BARE_WORD.matcher(failure.error() == null ? "" : failure.error());
            if ("quoteBareWord".equals(verdict.tool()) && m.find()) merged.quoteBareWord(m.group(1));
            else if ("addExampleColumn".equals(verdict.tool())) merged.addMissingColumns();
            else tools.fixSyntax();
        }
        return guarded(script, tools, failure.scenario(), RepairGuard.allowedForMerged(verdict.category()), failure.rows(), reply);
    }

    private static String scriptRequest(String script, String scenario, Verdict verdict, Set<Integer> rows) {
        String snippet = ScriptFindings.WHOLE.equals(scenario) || ScriptFindings.BACKGROUND.equals(scenario) ? script : ScriptBlocks.get(script, scenario);
        return AgentPrompts.request("agent3_request", "script", "scenario", scenario, "category", verdict.category(), "reason", verdict.reason(),
                "tool", verdict.tool() == null ? "沒有對應的工具" : verdict.tool(), "instruction", verdict.instruction(),
                "rows", rows.isEmpty() ? "全部" : rows.toString(), "snippet", snippet);
    }

    private static void applySuggested(ScriptRepairTools tools, Verdict verdict) {
        String tool = verdict.tool() != null ? verdict.tool() : switch (verdict.category()) {
            case "PLACEHOLDER" -> "quotePlaceholders";
            case "PATH" -> "fixScenarioPath";
            default -> "fixSyntax";
        };
        switch (tool) {
            case "quotePlaceholders" -> tools.quotePlaceholders();
            case "splitMixedAssertions" -> tools.splitMixedAssertions();
            case "addBackground" -> tools.addBackground();
            case "removeExtraAuth" -> tools.removeExtraAuth();
            case "fixScenarioPath" -> {
                tools.fixScenarioPath();
                if (tools.applied().isEmpty()) tools.removeMissingPaths();
            }
            default -> tools.fixSyntax();
        }
    }

    private static Result guarded(String before, ScriptRepairTools tools, String scenario, Set<RepairGuard.Allow> allowed, Set<Integer> rows, String reply) {
        if (reply != null && reply.contains(NEED_REJUDGE)) return new Result(before, null, List.of(), true, reply);
        String after = tools.script();
        if (after.equals(before)) return new Result(before, null, List.of(), true, "工具都沒有改變任何內容");
        List<String> violations = RepairGuard.check(before, after, scenario, allowed, rows);
        if (!violations.isEmpty()) return new Result(before, null, List.of(), true, "違反允許變動表，已還原：" + violations);
        return new Result(after, null, tools.applied(), false, reply == null ? "" : reply);
    }

    // ── B 線 ─────────────────────────────────────────────────────────

    public Result repairParams(SwaggerSpec.Endpoint endpoint, List<TestRow> rows, Set<Integer> targets, Verdict verdict) {
        return repairParams(endpoint, rows, targets, verdict, p -> List.of());
    }

    /**
     * @param rows       這個端點的所有列
     * @param targets    判決指到的列（編號）；其他列都凍結
     * @param realValues B 線已收集、名稱對得上的真實值；沒有模型時用
     */
    public Result repairParams(SwaggerSpec.Endpoint endpoint, List<TestRow> rows, Set<Integer> targets, Verdict verdict,
                               Function<ParamConstraint, List<String>> realValues) {
        ParamRepairTools tools = new ParamRepairTools(endpoint, rows, targets, spec);
        String reply = ask(AgentPrompts.AGENT3_PARAM, AgentPrompts.request("agent3_request", "param", "endpoint", endpoint.key,
                "category", verdict.category(), "reason", verdict.reason(), "instruction", verdict.instruction()), tools);
        if (reply == null) repairWithoutModel(tools, endpoint, rows, targets, realValues);
        if (reply != null && reply.contains(NEED_REJUDGE)) return new Result(null, rows, List.of(), true, reply);
        if (tools.applied().isEmpty()) return new Result(null, rows, List.of(), true, "工具都沒有改變任何內容");
        List<String> violations = tools.violations(rows);
        if (!violations.isEmpty()) return new Result(null, rows, List.of(), true, "後驗證沒過，已還原：" + violations);
        return new Result(null, tools.rows(), new ArrayList<>(tools.applied()), false, reply == null ? "" : reply);
    }

    /** 格式問題先清理；id 或路徑參數換成真實值；其他換成規則表的下一個同類候選值。 */
    private static void repairWithoutModel(ParamRepairTools tools, SwaggerSpec.Endpoint endpoint, List<TestRow> rows, Set<Integer> targets,
                                           Function<ParamConstraint, List<String>> realValues) {
        for (int i : targets) {
            int before = tools.applied().size();
            tools.cleanValues(i);
            if (tools.applied().size() > before) continue;
            TestRow row = rows.get(i);
            String violated = row.violated();
            int colon = violated.indexOf(':');
            if (colon > 0) {
                tools.regenParamValues(i, violated.substring(0, colon).trim(), "");
                continue;
            }
            boolean changed = false;
            for (String name : row.values().keySet()) {
                ParamConstraint p = endpoint.param(name);
                if (p == null || !("path".equals(p.in) || ParamCandidateFinder.isId(p))) continue;
                for (String real : realValues.apply(p)) {
                    if (real.equals(row.values().get(name))) continue;
                    tools.regenParamValues(i, name, real);
                    changed = tools.applied().size() > before;
                    if (changed) break;
                }
                if (changed) break;
            }
            if (changed) continue;
            for (String name : row.values().keySet()) {
                tools.regenParamValues(i, name, "");
                if (tools.applied().size() > before) break;
            }
        }
    }
}
