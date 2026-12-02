package Karate;

import Karate.agent.ErrorJudgeAgent;
import Karate.agent.Failure;
import Karate.agent.RepairAgent;
import Karate.agent.RepairGuard;
import Karate.agent.RepairLoop;
import Karate.agent.Verdict;
import Karate.agent.VerifyAgent;
import Karate.tools.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/** 偵錯、修復、驗證 Agent。不呼叫真的 LLM。 */
class RepairAgentsTest {

    private static final String SWAGGER = """
            {"openapi":"3.0.0","servers":[{"url":"http://placeholder"}],"paths":{
              "/things":{"post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object","required":["name"],
                "properties":{"name":{"type":"string","minLength":1,"maxLength":5}}}}}},
                "responses":{"201":{"description":"ok"},"400":{"description":"bad"}}}}}}
            """;

    private static final String POS = "Then match [200, 201, 202, 204] contains responseStatus";
    private static final String NEG = "Then match [400, 401, 403, 404, 405, 406, 409, 410, 413, 414, 415, 422, 429, 431] contains responseStatus";

    private static String script(String base) {
        return "Feature: t\n\n  Background:\n    * url '" + base + "'\n\n  #001\n  Scenario Outline: create\n    Given path '/things'\n"
                + "    And request { \"name\": \"<name>\" }\n    When method post\n    " + POS + "\n    Examples:\n      | name |\n      | a |\n      | b |\n\n"
                + "  #002\n  Scenario: other\n    Given path '/things'\n    And request { \"name\": \"z\" }\n    When method post\n    " + POS + "\n";
    }

    private static Failure failure(String scenario, int status, String response, String snippet) {
        return new Failure(scenario + "|" + status, scenario, "POST /things", "status mismatch", snippet, "POST http://x/things", status, response,
                "斷言允許的狀態碼：[200, 201, 202, 204]", 2, null);
    }

    private static Verdict verdict(Verdict.Line line, String category, String instruction) {
        return new Verdict(line, "k", category, "r", "e", instruction, Verdict.Route.SCRIPT_REPAIR, "llm");
    }

    /** 每次回應一個固定的判決的假模型。 */
    private static ParamAgentTest.ScriptedModel saying(String... replies) {
        ParamAgentTest.ScriptedModel model = new ParamAgentTest.ScriptedModel();
        for (String r : replies) model.say(r);
        return model;
    }

    // ── Agent 2 ─────────────────────────────────────────────────────

    @Test
    void rulesDecideWithoutAskingTheModel() {
        ParamAgentTest.ScriptedModel model = saying();
        ErrorJudgeAgent judge = new ErrorJudgeAgent(model, SwaggerSpec.parse(SWAGGER));

        assertEquals("API_BUG", judge.judgeParams(List.of(failure("a", 500, "boom", "")), null).get(0).category());
        assertEquals("ENV", judge.judgeParams(List.of(failure("a", 429, "slow", "")), null).get(0).category());
        // 基準列回 404/409 是資料不存在或衝突：程式判成 PARAM_WRONG 去換值，不問模型、不判成 API_BUG
        Failure base404 = new Failure("POST /things" + ErrorJudgeAgent.BASE_ROW_KEY + "404", "POST /things 基準列", "POST /things", null, null,
                "{itemId=50}", 404, "not found", "這些值符合 Swagger，預期 API 接受", 1, null);
        Verdict data = judge.judgeParams(List.of(base404), null).get(0);
        assertEquals("PARAM_WRONG", data.category());
        assertEquals("rule", data.decidedBy());
        assertNull(ErrorJudgeAgent.baseRowDataRule(failure("a", 404, "x", "")), "不是基準列的 404 照舊判斷");
        Verdict merge = judge.traceMerged(List.of(new Failure("k", "a", null, "e", "", "POST http://x/things/%3Cid%3E", 404, "", "", 1, null)), List.of()).get(0);
        assertEquals("MERGE", merge.category());
        assertEquals(Verdict.Route.SCRIPT_REPAIR, merge.route(), "合併出錯也要先修");
        assertEquals("rule", merge.decidedBy());
        assertEquals(0, model.requests.size(), "規則表判得出來就不能叫 LLM");
    }

    @Test
    void modelVerdictMustUseAllowedCategoryAndRealEvidence() {
        String fake = "{\"category\":\"PARAM_WRONG\",\"reason\":\"r\",\"evidence\":\"這段不在輸入裡\",\"instruction\":\"改值\"}";
        String good = "{\"category\":\"PARAM_WRONG\",\"reason\":\"r\",\"evidence\":\"name too long\",\"instruction\":\"改值\"}";
        ParamAgentTest.ScriptedModel model = saying(fake, good);
        Verdict v = new ErrorJudgeAgent(model, SwaggerSpec.parse(SWAGGER))
                .judgeParams(List.of(failure("a", 400, "name too long", "")), null).get(0);
        assertEquals("PARAM_WRONG", v.category());
        assertEquals(Verdict.Route.PARAM_REPAIR, v.route());
        assertEquals(2, model.requests.size(), "證據不是來自輸入要退回重問一次");

        ParamAgentTest.ScriptedModel wrong = saying("{\"category\":\"什麼\"}", "不是 JSON");
        Verdict human = new ErrorJudgeAgent(wrong, SwaggerSpec.parse(SWAGGER)).judgeParams(List.of(failure("a", 400, "x", "")), null).get(0);
        assertEquals(Verdict.NEEDS_HUMAN, human.category(), "重問還是不合規要標需人工");
    }

    @Test
    void unstableResultIsTreatedAsEnvironment() {
        String good = "{\"category\":\"PARAM_WRONG\",\"reason\":\"r\",\"evidence\":\"bad name value\",\"instruction\":\"改值\"}";
        Verdict v = new ErrorJudgeAgent(saying(good), SwaggerSpec.parse(SWAGGER))
                .judgeParams(List.of(failure("a", 400, "bad name value", "")), f -> 200).get(0);
        assertEquals("ENV", v.category(), "重打結果不同就不能採用判決");
    }

    @Test
    void withoutAModelNothingIsGuessed() {
        ErrorJudgeAgent judge = new ErrorJudgeAgent(null, SwaggerSpec.parse(SWAGGER));
        assertEquals(Verdict.NEEDS_HUMAN, judge.traceMerged(List.of(failure("a", 400, "x", "")), List.of()).get(0).category());
    }

    @Test
    void systemMessagesFromThePromptFolderReachTheModel() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER);
        ParamAgentTest.ScriptedModel judged = saying("{}");
        new ErrorJudgeAgent(judged, spec).traceMerged(List.of(failure("a", 400, "x", "")), List.of());
        assertTrue(judged.requests.get(0).messages().toString().contains("錯誤原因追蹤員"), judged.requests.get(0).toString());

        ParamAgentTest.ScriptedModel repaired = saying("需重判：不是語法問題");
        new RepairAgent(repaired, spec).repairSkeleton(script("http://x"), "create", verdict(Verdict.Line.SKELETON, "SYNTAX", "修"));
        assertTrue(repaired.requests.get(0).messages().toString().contains("語法修復師"), repaired.requests.get(0).toString());
        assertFalse(repaired.requests.get(0).toolSpecifications().isEmpty());

        ParamAgentTest.ScriptedModel verified = saying("{\"instruction\":\"改\"}");
        TestRow row = new TestRow("x", TestRow.POSITIVE, java.util.Map.of(), "", "program", false);
        VerifyAgent.Result result = new VerifyAgent(verified).verifyParams(spec.endpoints().iterator().next(), List.of(row), List.of(), java.util.Set.of(), r -> 200, -1);
        assertEquals("llm", result.decidedBy());
        assertTrue(verified.requests.get(0).messages().toString().contains("修復驗收員"), verified.requests.get(0).toString());
    }

    // ── Agent 3 ─────────────────────────────────────────────────────

    @Test
    void guardRevertsARepairThatWidensTheAssertion() {
        String before = script("http://x");
        // 假模型把斷言放寬：看起來修好了，其實把問題蓋掉
        String widened = ScriptBlocksHelper.block(before).replace(POS, "Then match [200, 201, 202, 204, 400] contains responseStatus");
        ParamAgentTest.ScriptedModel model = new ParamAgentTest.ScriptedModel();
        model.callTool("replaceScenario", "{\"newScenario\":" + new com.fasterxml.jackson.databind.node.TextNode(widened) + "}");
        model.say("修好了");
        RepairAgent.Result r = new RepairAgent(model, SwaggerSpec.parse(SWAGGER))
                .repairMerged(before, failure("create", 400, "bad", ""), verdict(Verdict.Line.MERGED, "SCRIPT", "修"));
        assertTrue(r.needsRejudge(), r.reason());
        assertEquals(before, r.script(), "違反就要還原");
        assertTrue(r.reason().contains("放寬"), r.reason());
    }

    @Test
    void agentCanSayItCannotRepair() {
        ParamAgentTest.ScriptedModel model = saying("需重判：這不是語法問題");
        RepairAgent.Result r = new RepairAgent(model, SwaggerSpec.parse(SWAGGER))
                .repairSkeleton(script("http://x"), "create", verdict(Verdict.Line.SKELETON, "SYNTAX", "修"));
        assertTrue(r.needsRejudge());
    }

    @Test
    void withoutAModelTheCategoryPicksTheTool() {
        String bare = script("http://x").replace("    And request { \"name\": \"<name>\" }\n", "    And param name = <name>\n");
        RepairAgent.Result r = new RepairAgent(null, SwaggerSpec.parse(SWAGGER))
                .repairSkeleton(bare, "create", verdict(Verdict.Line.SKELETON, "PLACEHOLDER", "補引號"));
        assertFalse(r.needsRejudge(), r.reason());
        assertTrue(r.script().contains("And param name = '<name>'"), r.script());
    }

    @Test
    void paramRepairOnlyTouchesTargetRows() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER);
        SwaggerSpec.Endpoint ep = spec.endpoint("POST /things");
        List<TestRow> rows = List.of(
                new TestRow(ep.key, TestRow.POSITIVE, Map.of("name", "ok"), "", "program", false),
                new TestRow(ep.key, TestRow.NEG_4XX, Map.of("name", "toolongvalue"), "name: 太長", "program", false));
        RepairAgent.Result r = new RepairAgent(null, spec).repairParams(ep, rows, Set.of(1), verdict(Verdict.Line.PARAM, "PARAM_WRONG", "換值"));
        assertFalse(r.needsRejudge(), r.reason());
        assertEquals(rows.get(0), r.rows().get(0), "其他列不能動");
        assertNotEquals("toolongvalue", r.rows().get(1).values().get("name"));
        assertNotNull(SwaggerSpec.parse(SWAGGER).endpoint(ep.key).param("name").validate(r.rows().get(1).values().get("name")), "新值還是要違反約束");
    }

    // ── Agent 4 ─────────────────────────────────────────────────────

    private record Api(HttpServer server, String base) implements AutoCloseable {
        @Override
        public void close() {
            server.stop(0);
        }
    }

    /** name 長度 1~5 回 201，否則 400。 */
    private static Api api() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/things", x -> {
            String body = new String(x.getRequestBody().readAllBytes());
            var m = java.util.regex.Pattern.compile("\"name\"\\s*:\\s*\"([^\"]*)\"").matcher(body);
            boolean ok = m.find() && !m.group(1).isEmpty() && m.group(1).length() <= 5;
            x.sendResponseHeaders(ok ? 201 : 400, -1);
            x.close();
        });
        server.start();
        return new Api(server, "http://127.0.0.1:" + server.getAddress().getPort());
    }

    private static Function<String, KarateExecutor.ExecutionResult> runner() {
        KarateExecutor ex = new KarateExecutor(KarateExecutor.ExecutorConfig.realRun().executeTimeoutSeconds(30).connectTimeoutMs(2000).readTimeoutMs(3000));
        return s -> ex.executeTest(s, "repair", KarateExecutor.TestMode.EXECUTE);
    }

    private static KarateExecutor executor() {
        return new KarateExecutor(KarateExecutor.ExecutorConfig.realRun().executeTimeoutSeconds(30).connectTimeoutMs(2000).readTimeoutMs(3000));
    }

    private static VerifyAgent.MergedEnv mergedEnv() {
        KarateExecutor ex = executor();
        return new VerifyAgent.MergedEnv(s -> ex.executeTest(s, "dry", KarateExecutor.TestMode.DRY_RUN), runner(), r -> false, OperationGraph.EMPTY, null);
    }

    private static VerifyAgent.SkeletonEnv skeletonEnv(SwaggerSpec spec, Function<String, List<SwaggerBasedValidator.ValidationIssue>> issues) {
        KarateExecutor ex = executor();
        return new VerifyAgent.SkeletonEnv(s -> ex.executeTest(s, "dry", KarateExecutor.TestMode.DRY_RUN), issues, spec);
    }

    @Test
    void passingChecksNeverCallTheModel() throws Exception {
        try (Api api = api()) {
            String before = script(api.base()).replace("| b |", "| toolongvalue |");
            String after = script(api.base());
            ParamAgentTest.ScriptedModel model = saying();
            // 修 Examples 的值違反合併線的凍結，所以只驗證重跑的部分：用沒有改值的腳本
            VerifyAgent.Result r = new VerifyAgent(model).verifyMerged(after, after, failure("create", 400, "bad", ""), "SCRIPT", Set.of("other#-1"), mergedEnv());
            assertTrue(r.passed(), r.failedChecks().toString());
            assertEquals(0, model.requests.size(), "全部通過不能叫 LLM");

            VerifyAgent.Result failing = new VerifyAgent(null).verifyMerged(before, before, failure("create", 400, "bad", ""), "SCRIPT", Set.of("other#-1"), mergedEnv());
            assertEquals(VerifyAgent.Decision.BACK_TO_REPAIR, failing.decision(), "原本的失敗還在要退回修復：" + failing.failedChecks());
        }
    }

    @Test
    void aFailureThatWasPassingBeforeGoesBackToJudge() throws Exception {
        try (Api api = api()) {
            String broken = script(api.base()).replace("| a |", "| toolongvalue |");
            VerifyAgent.Result r = new VerifyAgent(null).verifyMerged(broken, broken, failure("other", 400, "bad", ""), "SCRIPT", Set.of("create#0"), mergedEnv());
            assertEquals(VerifyAgent.Decision.BACK_TO_JUDGE, r.decision(), r.failedChecks().toString());
        }
    }

    @Test
    void modelCannotPassWhenChecksFail() throws Exception {
        try (Api api = api()) {
            String broken = script(api.base()).replace("| a |", "| toolongvalue |");
            ParamAgentTest.ScriptedModel model = saying("{\"decision\":\"PASS\",\"instruction\":\"沒問題\"}");
            VerifyAgent.Result r = new VerifyAgent(model).verifyMerged(broken, broken, failure("create", 400, "bad", ""), "SCRIPT", Set.of(), mergedEnv());
            assertFalse(r.passed(), "有失敗項不可判通過，LLM 只寫指示");
            assertEquals("沒問題", r.instruction());
            assertEquals(1, model.requests.size());
        }
    }

    @Test
    void paramVerifyResendsAndChecksOtherRows() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER);
        SwaggerSpec.Endpoint ep = spec.endpoint("POST /things");
        TestRow keep = new TestRow(ep.key, TestRow.POSITIVE, Map.of("name", "ok"), "", "program", false);
        TestRow before = new TestRow(ep.key, TestRow.NEG_4XX, Map.of("name", "toolongvalue"), "name: 太長", "program", false);
        TestRow after = new TestRow(ep.key, TestRow.NEG_4XX, Map.of("name", "aaaaaa"), "name: 太長", "program", false);

        VerifyAgent agent = new VerifyAgent(null);
        assertTrue(agent.verifyParams(ep, List.of(keep, before), List.of(keep, after), Set.of(1), r -> 400, 201).passed());
        assertEquals(VerifyAgent.Decision.BACK_TO_REPAIR, agent.verifyParams(ep, List.of(keep, before), List.of(keep, after), Set.of(1), r -> 201, 201).decision(),
                "不採信已修好：重打還是不符就退回");
        assertEquals(VerifyAgent.Decision.BACK_TO_JUDGE, agent.verifyParams(ep, List.of(keep, before), List.of(keep, after), Set.of(1), r -> 500, 201).decision(),
                "出現不同種類的不符要退回判斷");
    }

    // ── 串起來 ───────────────────────────────────────────────────────

    @Test
    void loopFixesARealBrokenScriptWithoutAModel() throws Exception {
        try (Api api = api()) {
            SwaggerSpec spec = SwaggerSpec.parse(SWAGGER.replace("http://placeholder", api.base()));
            String broken = script(api.base()).replace("    And request { \"name\": \"<name>\" }\n", "    And param name = <name>\n    And request { \"name\": \"a\" }\n");
            RepairLoop loop = new RepairLoop(new ErrorJudgeAgent(null, spec), new RepairAgent(null, spec), new VerifyAgent(null));
            List<KarataSyntaxDetector.Problem> problems = new ArrayList<>();
            problems.add(new KarataSyntaxDetector.Problem(0, "create", "參數未加引號", "name"));

            RepairLoop.Report report = loop.runSkeleton(broken, Failure.fromSyntax(broken, problems), skeletonEnv(spec, s -> List.of()));

            assertTrue(report.needHuman().isEmpty(), report.needHuman() + " " + report.log());
            assertTrue(report.script().contains("And param name = '<name>'"), report.script());
        }
    }

    @Test
    void loopStopsAtTheRoundLimit() throws Exception {
        try (Api api = api()) {
            SwaggerSpec spec = SwaggerSpec.parse(SWAGGER.replace("http://placeholder", api.base()));
            // 腳本修不好：每輪修復都沒有改變內容，輪數到了要記需人工，不能卡住
            String good = "{\"category\":\"SCRIPT\",\"reason\":\"r\",\"evidence\":\"Scenario Outline: create\",\"instruction\":\"修\"}";
            List<String> replies = new ArrayList<>();
            for (int i = 0; i < 12; i++) replies.add(i % 2 == 0 ? good : "需重判");
            ParamAgentTest.ScriptedModel judgeModel = saying(replies.stream().filter(good::equals).toArray(String[]::new));
            ParamAgentTest.ScriptedModel repairModel = saying("需重判", "需重判", "需重判", "需重判");
            RepairLoop loop = new RepairLoop(new ErrorJudgeAgent(judgeModel, spec), new RepairAgent(repairModel, spec), new VerifyAgent(null));
            String script = script(api.base());
            RepairLoop.Report report = loop.runMerged(script, List.of(failure("create", 400, "bad", ScriptBlocksHelper.block(script))), List.of(), Set.of("other#-1"), mergedEnv(), new java.util.HashMap<>(), f -> null);
            assertEquals(1, report.needHuman().size(), report.log().toString());
            assertTrue(report.needHuman().get(0).contains("超過"), report.needHuman().toString());
            assertEquals(script, report.script());
        }
    }

    @Test
    void paramLoopRepairsThenVerifiesAndReportsOthers() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER);
        SwaggerSpec.Endpoint ep = spec.endpoint("POST /things");
        TestRow keep = new TestRow(ep.key, TestRow.POSITIVE, Map.of("name", "ok"), "", "program", false);
        TestRow wrong = new TestRow(ep.key, TestRow.NEG_4XX, Map.of("name", "toolongvalue"), "name: 太長", "program", false);
        String paramWrong = "{\"category\":\"PARAM_WRONG\",\"reason\":\"r\",\"evidence\":\"accepted\",\"instruction\":\"換值\"}";
        String spec404 = "{\"category\":\"SPEC_UNDEFINED\",\"reason\":\"r\",\"evidence\":\"accepted\",\"instruction\":\"補狀態碼\"}";
        RepairLoop loop = new RepairLoop(new ErrorJudgeAgent(saying(paramWrong, spec404), spec), new RepairAgent(null, spec), new VerifyAgent(null));

        RepairLoop.Report report = loop.runParams(ep, List.of(keep, wrong),
                List.of(failure("wrong", 201, "accepted", ""), failure("spec", 201, "accepted", "")),
                f -> Set.of(1), r -> 400, null, p -> List.of());

        assertTrue(report.needHuman().isEmpty(), report.needHuman() + " " + report.log());
        assertEquals(keep, report.rows().get(0), "其他列不能動");
        assertNotEquals("toolongvalue", report.rows().get(1).values().get("name"));
        assertEquals(Verdict.Route.SPEC_REPORT, report.verdicts().get(1).route(), "Spec 問題只進報告，不修參數");

        RepairLoop stubborn = new RepairLoop(new ErrorJudgeAgent(saying(paramWrong), spec), new RepairAgent(null, spec), new VerifyAgent(null));
        RepairLoop.Report stuck = stubborn.runParams(ep, List.of(keep, wrong), List.of(failure("wrong", 201, "accepted", "")), f -> Set.of(1), r -> 201, null, p -> List.of());
        assertEquals(1, stuck.needHuman().size(), "重打一直不符，" + RepairLoop.PARAM_ROUNDS + " 輪後記需人工：" + stuck.log());
        assertEquals("toolongvalue", stuck.rows().get(1).values().get("name"), "沒驗收通過不能留下");
    }

    @Test
    void llmCannotChangeTheExpectedStatus() {
        String before = script("http://x");
        assertTrue(RepairGuard.sameExpectations(before, before.replace("| a |", "| c |")), "改語法或值可以");
        assertFalse(RepairGuard.sameExpectations(before, before.replace(POS, NEG)), "依實際回應翻斷言不行");
    }

    // ── 嚴重問題的回歸測試 ───────────────────────────────────────────

    private static String twoBareScenarios() {
        return script("http://x").replace("    And request { \"name\": \"<name>\" }\n", "    And param name = <name>\n")
                .replace("  #002\n  Scenario: other\n    Given path '/things'\n    And request { \"name\": \"z\" }\n    When method post\n    " + POS + "\n",
                        "  #002\n  Scenario Outline: other\n    Given path '/things'\n    And param name = <name>\n    When method post\n    " + POS + "\n    Examples:\n      | name |\n      | z |\n");
    }

    @Test
    void repairOnlyTouchesTheTargetScenarioEvenIfOthersHaveTheSameProblem() {
        String before = twoBareScenarios();
        RepairAgent.Result r = new RepairAgent(null, SwaggerSpec.parse(SWAGGER)).repairSkeleton(before, "create", verdict(Verdict.Line.SKELETON, "PLACEHOLDER", "補引號"));
        assertFalse(r.needsRejudge(), r.reason());
        assertEquals(1, r.script().split("And param name = '<name>'", -1).length - 1, r.script());
        assertTrue(r.script().contains("And param name = <name>"), "別的 Scenario 不能動：" + r.script());
    }

    @Test
    void fixingOneKindOfProblemIsNotBlockedByAnotherKindInTheSameScenario() throws Exception {
        try (Api api = api()) {
            String base = api.base();
            String before = script(base).replace("    And request { \"name\": \"<name>\" }\n", "    And param name = <name>\n");
            String after = before.replace("And param name = <name>", "And param name = '<name>'");
            Failure quoted = new Failure("create|參數未加引號", "create", null, "參數未加引號：name", null, null, -1, null, null, 1, null);
            List<SwaggerBasedValidator.ValidationIssue> other = List.of(new SwaggerBasedValidator.ValidationIssue(0, "create", "多餘的API Key", "x"));
            VerifyAgent.Result r = new VerifyAgent(null).verifySkeleton(before, after, quoted, "PLACEHOLDER", skeletonEnv(SwaggerSpec.parse(SWAGGER), s -> other));
            assertTrue(r.passed(), "還有另一種問題不能讓這一組失敗：" + r.failedChecks());
        }
    }

    @Test
    void afterRejudgeTheNewVerdictDecidesWhetherToRepair() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER);
        SwaggerSpec.Endpoint ep = spec.endpoint("POST /things");
        TestRow row = new TestRow(ep.key, TestRow.POSITIVE, Map.of("name", "abc"), "", "llm", false);
        String paramWrong = "{\"category\":\"PARAM_WRONG\",\"reason\":\"r\",\"evidence\":\"rejected\",\"instruction\":\"換值\"}";
        String specWrong = "{\"category\":\"SPEC_WRONG\",\"reason\":\"r\",\"evidence\":\"rejected\",\"instruction\":\"寫報告\"}";
        ParamAgentTest.ScriptedModel repairs = saying("需重判");
        RepairLoop loop = new RepairLoop(new ErrorJudgeAgent(saying(paramWrong, specWrong), spec), new RepairAgent(repairs, spec), new VerifyAgent(null));
        RepairLoop.Report report = loop.runParams(ep, List.of(row), List.of(failure("a", 400, "rejected", "")), f -> Set.of(0), r -> 400, null, p -> List.of());
        assertEquals(1, repairs.requests.size(), "重判後不是參數問題就不能再修");
        assertEquals("SPEC_WRONG", report.verdicts().get(0).category(), "報告要記最後的判決");
        assertTrue(report.needHuman().isEmpty(), report.needHuman().toString());
    }

    @Test
    void anotherFailingRowInTheOutlineDoesNotBlockTheFix() throws Exception {
        try (Api api = api()) {
            String script = script(api.base()).replace("| b |", "| toolongvalue |");
            Failure onlyFirstRow = new Failure("k", "create", "POST /things", "x", null, null, 400, "", "", 1, null, Set.of(0));
            VerifyAgent.Result r = new VerifyAgent(null).verifyMerged(script, script, onlyFirstRow, "SCRIPT", Set.of(), mergedEnv());
            assertTrue(r.passed(), "第 1 列的失敗是別的問題：" + r.failedChecks());
        }
    }

    @Test
    void repairCannotDropARequestParameterToPass() {
        String before = script("http://x");
        String dropped = ScriptBlocksHelper.block(before).replace("    And request { \"name\": \"<name>\" }\n", "");
        ParamAgentTest.ScriptedModel model = new ParamAgentTest.ScriptedModel();
        model.callTool("replaceScenario", "{\"newScenario\":" + new com.fasterxml.jackson.databind.node.TextNode(dropped) + "}");
        model.say("修好了");
        RepairAgent.Result r = new RepairAgent(model, SwaggerSpec.parse(SWAGGER)).repairMerged(before, failure("create", 400, "bad", ""), verdict(Verdict.Line.MERGED, "SCRIPT", "修"));
        assertTrue(r.needsRejudge() && r.reason().contains("請求內容"), r.reason());
        assertEquals(before, r.script());
    }

    @Test
    void shortOrCopiedLabelEvidenceIsRejected() {
        String tooShort = "{\"category\":\"PARAM_WRONG\",\"reason\":\"r\",\"evidence\":\"bad\",\"instruction\":\"改值\"}";
        ParamAgentTest.ScriptedModel model = saying(tooShort, tooShort);
        Verdict v = new ErrorJudgeAgent(model, SwaggerSpec.parse(SWAGGER)).judgeParams(List.of(failure("a", 400, "bad request body", "")), null).get(0);
        assertEquals(Verdict.NEEDS_HUMAN, v.category());
    }

    @Test
    void judgedFailuresAreNotAskedAgainInTheNextRound() throws Exception {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER);
        String good = "{\"category\":\"SPEC\",\"reason\":\"r\",\"evidence\":\"Scenario Outline: create\",\"instruction\":\"寫報告\"}";
        ParamAgentTest.ScriptedModel judge = saying(good);
        RepairLoop loop = new RepairLoop(new ErrorJudgeAgent(judge, spec), new RepairAgent(null, spec), new VerifyAgent(null));
        String script = script("http://x");
        Map<String, Verdict> memory = new java.util.HashMap<>();
        Failure f = failure("create", 400, "bad", ScriptBlocksHelper.block(script));
        loop.runMerged(script, List.of(f), List.of(), Set.of(), null, memory, x -> null);
        loop.runMerged(script, List.of(f), List.of(), Set.of(), null, memory, x -> null);
        assertEquals(1, judge.requests.size(), "判過的不再問");
    }

    @Test
    void missingBackgroundAndWrongClassAreFoundAndPrefilteredProblemsAreOnlyRecorded() {
        String script = "Feature: t\n\n  Scenario: create invalid thing\n    Given path '/things'\n    When method post\n    Then status 201\n";
        List<KarataSyntaxDetector.Problem> toFix = Karate.agent.ScriptFindings.toFix(script, List.of(new KarataSyntaxDetector.Problem(0, "x", "未使用的變數", "d")),
                List.of(new SwaggerBasedValidator.ValidationIssue(0, "x", "StatusCode不在Swagger中", "d")));
        List<String> types = toFix.stream().map(p -> p.type).toList();
        assertEquals(List.of("缺少Background", "斷言類別不對"), types);
    }

    @Test
    void extraAuthIsRemovedFromTheBackgroundOnly() {
        String before = script("http://x").replace("    * url 'http://x'\n", "    * url 'http://x'\n    * header Authorization = 'abc'\n");
        Verdict v = new Verdict(Verdict.Line.SKELETON, "k", "STRUCTURE", "r", "e", "移除", Verdict.Route.SYNTAX_REPAIR, "rule", "removeExtraAuth");
        RepairAgent.Result r = new RepairAgent(null, SwaggerSpec.parse(SWAGGER)).repairSkeleton(before, "Background", v);
        assertFalse(r.needsRejudge(), r.reason());
        assertFalse(r.script().contains("Authorization"), r.script());
        assertTrue(r.script().contains("* url 'http://x'"), r.script());
    }

    @Test
    void missingExamplesColumnIsAddedWithoutTouchingExistingValues() {
        String before = script("http://x").replace("    When method post\n    " + POS + "\n    Examples", "    And param extra = '<extra>'\n    When method post\n    " + POS + "\n    Examples");
        ParamAgentTest.ScriptedModel model = new ParamAgentTest.ScriptedModel();
        model.callTool("addExampleColumn", "{\"column\":\"extra\",\"value\":\"v\"}");
        model.say("修好了");
        RepairAgent.Result r = new RepairAgent(model, SwaggerSpec.parse(SWAGGER)).repairMerged(before, failure("create", 400, "bad", ""), verdict(Verdict.Line.MERGED, "MERGE", "補欄位"));
        assertFalse(r.needsRejudge(), r.reason());
        assertTrue(r.script().contains("| name | extra |") && r.script().contains("| a | v |") && r.script().contains("| b | v |"), r.script());
    }

    @Test
    void ruleTableKnowsEveryDetectorTypeWithoutTheModel() {
        ParamAgentTest.ScriptedModel model = saying();
        ErrorJudgeAgent judge = new ErrorJudgeAgent(model, SwaggerSpec.parse(SWAGGER));
        for (String type : List.of("拼寫錯誤", "缺少冒號", "引號不成對", "雙單引號參數值", "重複步驟", "path參數缺少引號", "參數未加引號", "缺少角括號", "缺少Examples",
                "錯用assert", "應該用match", "步驟順序錯誤", "未定義變數", "變數命名不合法", "空步驟", "Java語法錯誤", "檢測到Java語法", "URL不在Swagger中", "path語法錯誤", "多餘的API Key", "多餘的認證Header")) {
            Verdict v = judge.diagnoseSyntax(List.of(new Failure("k", "create", null, type + "：描述", null, null, -1, null, null, 1, null))).get(0);
            assertEquals("rule", v.decidedBy(), type);
        }
        assertEquals(0, model.requests.size());
    }

    /** 測試用：取出 create 這一段。 */
    private static final class ScriptBlocksHelper {
        static String block(String script) {
            int start = script.indexOf("Scenario Outline: create");
            int end = script.indexOf("\n\n  #002", start);
            return script.substring(start, end);
        }
    }
}
