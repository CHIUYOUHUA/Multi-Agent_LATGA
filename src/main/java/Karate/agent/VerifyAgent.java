package Karate.agent;

import Karate.tools.KarataSyntaxDetector;
import Karate.tools.KarateExecutor;
import Karate.tools.OperationGraph;
import Karate.tools.ParamRowValidator;
import Karate.tools.ScriptCalls;
import Karate.tools.SwaggerBasedValidator;
import Karate.tools.SwaggerSpec;
import Karate.tools.TestRow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * 驗證 Agent：不採信「已修好」，由程式重新跑和檢查，每一項都跟修改前比，只看這一組的問題。
 *   全部通過 → 採用，不叫 LLM。
 *   有沒過的 → 程式決定退回修復（原本的錯還在、改壞了）或退回偵錯（出現新的錯）；
 *              LLM 看檢查結果和修改前後的差異，寫給下一位的指示，沒有模型或不合格由程式寫。
 */
public final class VerifyAgent {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_ASKS = 2;
    private static final int MAX_DIFF_LINES = 40;
    private static final int UNPARSABLE = 1_000_000;

    public enum Decision { PASS, BACK_TO_REPAIR, BACK_TO_JUDGE }

    public interface Assistant {
        String decide(String failedChecks);
    }

    /**
     * @param decidedBy rule（全部通過或由程式寫指示）/ llm
     * @param passedRows 合併線：這次重跑通過的列，採用後更新「原本通過」的名單
     */
    public record Result(Decision decision, List<String> failedChecks, String instruction, String decidedBy, Set<String> passedRows) {
        public boolean passed() {
            return decision == Decision.PASS;
        }
    }

    /**
     * A 線驗證要用到的環境。
     * @param dryRun 只檢查語法、不發請求的 Karate 執行
     * @param issues Swagger 比對找到的問題
     */
    public record SkeletonEnv(Function<String, KarateExecutor.ExecutionResult> dryRun,
                              Function<String, List<SwaggerBasedValidator.ValidationIssue>> issues, SwaggerSpec spec) {}

    /**
     * 合併線驗證要用到的環境。
     * @param dryRun    只檢查語法、不發請求的 Karate 執行
     * @param run       真的執行腳本
     * @param dataState Swagger 有宣告的 409：資料狀態，不算修復造成的
     * @param graph     操作相依圖；沒有時跑目標前面所有的 Scenario
     */
    public record MergedEnv(Function<String, KarateExecutor.ExecutionResult> dryRun, Function<String, KarateExecutor.ExecutionResult> run,
                            Predicate<KarateExecutor.ScenarioRecord> dataState, OperationGraph graph, SwaggerSpec spec) {}

    private final Assistant assistant;

    public VerifyAgent(ChatModel model) {
        this.assistant = model == null ? null : AiServices.builder(Assistant.class).chatModel(model)
                .systemMessageProvider(memoryId -> AgentPrompts.system(AgentPrompts.AGENT4_VERIFY)).build();
    }

    // ── A 線 ─────────────────────────────────────────────────────────

    public Result verifySkeleton(String before, String after, Failure failure, String category, SkeletonEnv env) {
        List<String> fixAgain = new ArrayList<>(), newErrors = new ArrayList<>();
        KarateExecutor.ExecutionResult dry = env.dryRun().apply(after);
        if (failures(dry) > failures(env.dryRun().apply(before))) newErrors.add("C1 dry-run 的失敗變多了");

        List<KarataSyntaxDetector.Problem> oldProblems = problems(before, env), nowProblems = problems(after, env);
        String scenario = failure.scenario();
        if (failure.wholeScript()) {
            if (!dry.isSyntaxValid()) fixAgain.add("C2 Karate 還是讀不進去：" + dry.getSyntaxErrors());
        } else {
            for (KarataSyntaxDetector.Problem p : nowProblems)
                if (p.scenarioName.equals(scenario) && p.type.equals(failure.type())) fixAgain.add("C2 原本的錯還在：" + p.type + " " + p.description);
            if (count(nowProblems, scenario) > count(oldProblems, scenario)) newErrors.add("C3 這個 Scenario 的問題變多了");
        }
        if (nowProblems.size() > oldProblems.size()) newErrors.add("C3 整份腳本的問題從 " + oldProblems.size() + " 個變成 " + nowProblems.size() + " 個");

        RepairGuard.check(before, after, scenario, RepairGuard.allowedFor(category)).forEach(v -> fixAgain.add("C4/C5 " + v));

        String newBlock = ScriptBlocks.get(after, scenario);
        if (newBlock != null) ScriptBlocks.examplesProblems(new ScriptBlocks.Block(scenario, newBlock)).forEach(p -> fixAgain.add("C6 " + p));

        if (env.issues() != null && swaggerCount(env.issues().apply(after)) > swaggerCount(env.issues().apply(before))) fixAgain.add("C7 和 Swagger 比對的問題變多了");
        if (newBlock != null && env.spec() != null && !pathsInSwagger(before, after, scenario, env.spec())) fixAgain.add("C7 改過的路徑不在 Swagger 裡");
        return conclude(fixAgain, newErrors, before, after, Set.of());
    }

    private static int failures(KarateExecutor.ExecutionResult r) {
        return r.isSyntaxValid() ? r.getScenariosFailed() : UNPARSABLE;
    }

    private static List<KarataSyntaxDetector.Problem> problems(String script, SkeletonEnv env) {
        List<KarataSyntaxDetector.Problem> detected = new KarataSyntaxDetector().detect(script).problems;
        return ScriptFindings.toFix(script, detected, env.issues() == null ? List.of() : env.issues().apply(script));
    }

    private static long count(List<KarataSyntaxDetector.Problem> problems, String scenario) {
        return problems.stream().filter(p -> p.scenarioName.equals(scenario)).count();
    }

    private static long swaggerCount(List<SwaggerBasedValidator.ValidationIssue> issues) {
        return issues.stream().filter(i -> !ScriptFindings.recordOnly(i.type)).count();
    }

    private static boolean pathsInSwagger(String before, String after, String scenario, SwaggerSpec spec) {
        String oldBlock = ScriptBlocks.get(before, scenario), newBlock = ScriptBlocks.get(after, scenario);
        if (oldBlock == null || ScriptBlocks.paths(oldBlock).equals(ScriptBlocks.paths(newBlock))) return true;
        List<String> paths = ScriptBlocks.paths(newBlock), methods = ScriptBlocks.methods(newBlock);
        if (paths.isEmpty() || methods.isEmpty()) return false;
        String path = paths.get(0).replaceAll("^'|'$", "").replaceAll("<[^>]+>", "1");
        return spec.matchEndpoint(methods.get(0).toUpperCase(), path) != null;
    }

    // ── B 線 ─────────────────────────────────────────────────────────

    /**
     * @param send           用新值重打真實 API，回傳狀態碼
     * @param targets        被修的列
     * @param originalStatus 修之前 API 回的狀態碼：一樣代表同一個錯，退回修復；不一樣退回偵錯
     */
    public Result verifyParams(SwaggerSpec.Endpoint endpoint, List<TestRow> before, List<TestRow> after, Set<Integer> targets,
                               ToIntFunction<TestRow> send, int originalStatus) {
        List<String> fixAgain = new ArrayList<>(), newErrors = new ArrayList<>();
        if (before.size() != after.size()) fixAgain.add("列數從 " + before.size() + " 變成 " + after.size());
        Set<String> seen = new LinkedHashSet<>();
        for (TestRow r : after) if (!seen.add(r.cls() + r.values())) fixAgain.add("有重複的列：" + r.values());
        for (int i = 0; i < Math.min(before.size(), after.size()); i++) {
            TestRow r = after.get(i);
            if (!targets.contains(i)) {
                if (!r.equals(before.get(i))) fixAgain.add("其餘列被動到：第 " + i + " 列");
                continue;
            }
            if (r.values().containsValue("")) fixAgain.add("第 " + i + " 列有空值");
            ParamRowValidator.Verdict v = ParamRowValidator.check(endpoint, r.cls(), r.values(), r.violated(), "program", false, false);
            if (!v.accepted()) fixAgain.add("第 " + i + " 列不符合約束：" + v.reason());
            int status = send.applyAsInt(r);
            boolean expected = TestRow.POSITIVE.equals(r.cls()) ? status >= 200 && status < 300 : status >= 400 && status < 500;
            if (expected) continue;
            String text = "第 " + i + " 列預期 " + r.cls() + "，重打回 " + status;
            if (status >= 500 || (originalStatus >= 0 && status != originalStatus)) newErrors.add(text);
            else fixAgain.add(text);
        }
        return conclude(fixAgain, newErrors, before.toString(), after.toString(), Set.of());
    }

    // ── 合併線 ───────────────────────────────────────────────────────

    /** @param passedBefore 修復前通過的列（RepairLoop.rowId） */
    public Result verifyMerged(String before, String after, Failure failure, String category, Set<String> passedBefore, MergedEnv env) {
        List<String> fixAgain = new ArrayList<>(), newErrors = new ArrayList<>();
        String scenario = failure.scenario();
        if (failures(env.dryRun().apply(after)) > failures(env.dryRun().apply(before))) newErrors.add("C1 dry-run 的失敗變多了");
        RepairGuard.check(before, after, scenario, RepairGuard.allowedForMerged(category), failure.rows()).forEach(v -> fixAgain.add("C2/C3/C4 " + v));
        if (!callOrder(before, scenario).equals(callOrder(after, scenario))) fixAgain.add("C5 別的 Scenario 打 API 的順序被改了");
        if (toFixCount(after) > toFixCount(before)) newErrors.add("C6 語法問題變多了");
        String block = ScriptBlocks.get(after, scenario);
        if (block != null) ScriptBlocks.examplesProblems(new ScriptBlocks.Block(scenario, block)).forEach(p -> fixAgain.add("C7 " + p));

        String subset = ScriptBlocks.subset(after, scenario, env.graph(), env.spec());
        KarateExecutor.ExecutionResult result = env.run().apply(subset);
        if (hasEnvProblem(result)) result = env.run().apply(subset);

        Set<String> passedNow = new LinkedHashSet<>();
        for (KarateExecutor.ScenarioRecord r : result.getScenarioRecords()) {
            if (r.isSkipped()) continue;
            String id = RepairLoop.rowId(r);
            if (r.isPassed()) {
                passedNow.add(id);
                continue;
            }
            boolean isTarget = r.getName().equals(scenario) && (failure.rows().isEmpty() || failure.rows().contains(r.getExampleIndex()));
            if (isTarget) fixAgain.add("C8 原本的失敗還在：" + id);
            else if (passedBefore.contains(id) && !env.dataState().test(r) && !isEnvProblem(r)) newErrors.add("C9 原本通過的「" + id + "」現在失敗");
        }
        return conclude(fixAgain, newErrors, before, after, passedNow);
    }

    private static int toFixCount(String script) {
        return ScriptFindings.toFix(script, new KarataSyntaxDetector().detect(script).problems, List.of()).size();
    }

    private static boolean hasEnvProblem(KarateExecutor.ExecutionResult result) {
        return result.getScenarioRecords().stream().anyMatch(r -> !r.isPassed() && !r.isSkipped() && isEnvProblem(r));
    }

    static boolean isEnvProblem(KarateExecutor.ScenarioRecord r) {
        Integer s = r.getActualStatus();
        return "TIMEOUT".equals(r.getErrorType()) || (s != null && (s == 401 || s == 403 || s == 407 || s == 429));
    }

    private static List<String> callOrder(String script, String scenario) {
        List<String> out = new ArrayList<>();
        for (ScriptCalls.Call c : ScriptCalls.parse(script)) if (!c.scenarioName().equals(scenario)) out.add(c.endpoint());
        return out;
    }

    // ── 下結論 ───────────────────────────────────────────────────────

    private Result conclude(List<String> fixAgain, List<String> newErrors, String before, String after, Set<String> passedRows) {
        List<String> failed = new ArrayList<>(newErrors);
        failed.addAll(fixAgain);
        if (failed.isEmpty()) return new Result(Decision.PASS, List.of(), "", "rule", passedRows);
        Decision decision = newErrors.isEmpty() ? Decision.BACK_TO_REPAIR : Decision.BACK_TO_JUDGE;
        if (assistant != null) {
            String input = "下一步：" + decision + "\n檢查結果：\n" + String.join("\n", failed) + "\n修改前後的差異：\n" + diff(before, after);
            for (int i = 0; i < MAX_ASKS; i++) {
                try {
                    JsonNode n = JSON.readTree(ParamJson.extract(assistant.decide(input)));
                    String instruction = n.path("instruction").asText("");
                    if (!instruction.isBlank()) return new Result(decision, failed, instruction, "llm", passedRows);
                } catch (Exception ignored) {
                    // 不合格就重問，還是不行由程式寫
                }
            }
        }
        return new Result(decision, failed, String.join("；", failed), "rule", passedRows);
    }

    /** 只有一邊有的行。 */
    private static String diff(String before, String after) {
        List<String> oldLines = List.of(before.split("\n", -1)), newLines = List.of(after.split("\n", -1));
        List<String> out = new ArrayList<>();
        for (String l : oldLines) if (!newLines.contains(l) && out.size() < MAX_DIFF_LINES) out.add("- " + l);
        for (String l : newLines) if (!oldLines.contains(l) && out.size() < MAX_DIFF_LINES) out.add("+ " + l);
        return String.join("\n", out);
    }
}
