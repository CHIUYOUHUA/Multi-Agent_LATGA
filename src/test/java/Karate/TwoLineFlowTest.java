package Karate;

import FileChooser.MultiFileChooser.FileData;
import Karate.tools.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.request.ChatRequest;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 完整兩線流程：A 線 dry-run 回圈、B 線 HTTP 驗證、合併補齊、真實測試修復、消融開關。
 * 用本機 API 和假 LLM，不連外網。
 */
class TwoLineFlowTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static HttpServer server;
    private static String base;

    /**
     * 模擬的 API：
     *   只有 POST 回傳的 o1 這個訂單存在；qty 是 1~100 的整數、note 最長 5 個字。
     *   GET /search 什麼值都收（limit 超過上限也回 200），用來測 API 沒擋的情況。
     */
    @BeforeAll
    static void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            String query = ex.getRequestURI().getQuery();
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            int status = 404;
            String out = "{\"message\":\"not found\"}";

            if (path.equals("/health")) {
                status = 200;
                out = "{\"up\":true}";
            } else if (path.equals("/search")) {
                status = 200;
                out = "{\"items\":[]}";
            } else if (path.equals("/orders") && method.equals("POST")) {
                status = bodyOk(body) ? 201 : 400;
                out = status == 201 ? "{\"id\":\"o1\"}" : "{\"message\":\"bad body\"}";
            } else if (path.startsWith("/orders/")) {
                boolean exists = path.equals("/orders/o1");
                if (!exists) {
                    status = 404;
                } else if (method.equals("GET")) {
                    boolean okQuery = query == null || query.matches("verbose=(true|false)");
                    status = okQuery ? 200 : 400;
                    out = "{\"id\":\"o1\"}";
                } else if (method.equals("PUT")) {
                    status = bodyOk(body) ? 200 : 400;
                    out = "{\"id\":\"o1\"}";
                } else if (method.equals("DELETE")) {
                    status = 204;
                }
            }
            byte[] bytes = out.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            if (status == 204) {
                ex.sendResponseHeaders(204, -1);
            } else {
                ex.sendResponseHeaders(status, bytes.length);
                ex.getResponseBody().write(bytes);
            }
            ex.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static boolean bodyOk(String body) {
        try {
            JsonNode n = JSON.readTree(body);
            JsonNode qty = n.path("qty");
            if (!qty.isIntegralNumber() || qty.asInt() < 1 || qty.asInt() > 100) return false;
            return n.path("note").asText("").length() <= 5;
        } catch (Exception e) {
            return false;
        }
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    private static String swagger() {
        String order = "\"requestBody\":{\"content\":{\"application/json\":{\"schema\":{\"type\":\"object\",\"required\":[\"qty\"],"
                + "\"properties\":{\"qty\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":100},\"note\":{\"type\":\"string\",\"maxLength\":5}}}}}}";
        String id = "{\"name\":\"id\",\"in\":\"path\",\"required\":true,\"schema\":{\"type\":\"string\"}}";
        return "{\"openapi\":\"3.0.0\",\"info\":{\"title\":\"T\",\"version\":\"1\"},\"servers\":[{\"url\":\"" + base + "\"}],\"paths\":{"
                + "\"/health\":{\"get\":{\"responses\":{\"200\":{\"description\":\"ok\"}}}},"
                + "\"/search\":{\"get\":{\"parameters\":[{\"name\":\"limit\",\"in\":\"query\",\"schema\":{\"type\":\"integer\",\"maximum\":10}}],\"responses\":{\"200\":{\"description\":\"ok\"}}}},"
                + "\"/orders\":{\"post\":{" + order + ",\"responses\":{\"201\":{\"description\":\"ok\"}}}},"
                + "\"/orders/{id}\":{"
                + "\"get\":{\"parameters\":[" + id + ",{\"name\":\"verbose\",\"in\":\"query\",\"schema\":{\"type\":\"boolean\"}}],\"responses\":{\"200\":{\"description\":\"ok\"}}},"
                + "\"put\":{\"parameters\":[" + id + "]," + order + ",\"responses\":{\"200\":{\"description\":\"ok\"}}},"
                + "\"delete\":{\"parameters\":[" + id + "],\"responses\":{\"204\":{\"description\":\"ok\"}}}}"
                + "}}";
    }

    private static final String POS = StatusSets.POSITIVE_MATCH;

    private static String skeleton() {
        // 只寫了兩個端點，參數名也和 Swagger 不同：其他都要靠合併補齊
        return "```karate\nFeature: Orders\n\nBackground:\n    * url '" + base + "'\n\n"
                + "  Scenario Outline: Get order with valid id\n    Given path '/orders/<oid>'\n    When method get\n"
                + "    Then status 200\n    Examples:\n      | oid |\n      | 9 |\n\n"
                + "  Scenario: Health valid\n    Given path '/health'\n    When method get\n    Then " + POS + "\n```\n";
    }

    /** 記錄每一種 LLM 呼叫。 */
    private static final class FakeLlm implements ChatModel {
        final Function<String, String> answer;
        final List<String> prompts = new ArrayList<>();

        FakeLlm(Function<String, String> answer) { this.answer = answer; }

        @Override
        public synchronized ChatResponse call(Prompt prompt) {
            String text = prompt.getContents();
            prompts.add(text);
            return new ChatResponse(List.of(new Generation(new AssistantMessage(answer.apply(text)))));
        }
    }

    private record Run(String script, JsonNode metrics, FakeLlm llm) {}

    private Run run(FakeLlm llm, dev.langchain4j.model.chat.ChatModel agent, boolean agentEnabled) throws Exception {
        List<Path> dirs = List.of(Paths.get("output", "karate"), Paths.get("output", "karate-logs"), Paths.get("output", "metrics"));
        Set<Path> before = files(dirs);
        KarateGeneratorGPT gen = new KarateGeneratorGPT();
        gen.chatModel = llm;
        gen.agentChatModel = agent;
        gen.agentAEnabled = agentEnabled;
        gen.agentBEnabled = agentEnabled;
        gen.agentMergedEnabled = agentEnabled;
        try {
            gen.execute("structural", List.of(new FileData("swagger.json", swagger())), null);
            Set<Path> created = files(dirs);
            created.removeAll(before);
            Path feature = created.stream().filter(p -> p.toString().endsWith(".feature")).findFirst().orElseThrow();
            Path metrics = created.stream().filter(p -> p.getParent().endsWith("metrics") && p.toString().endsWith(".json")).findFirst().orElseThrow();
            String script = Files.readString(feature);
            System.out.println("──────── script ────────\n" + script);
            System.out.println("──────── metrics ────────\n" + Files.readString(metrics));
            return new Run(script, JSON.readTree(metrics.toFile()), llm);
        } finally {
            Set<Path> created = files(dirs);
            created.removeAll(before);
            for (Path p : created) Files.deleteIfExists(p);
        }
    }

    private static Set<Path> files(List<Path> dirs) throws Exception {
        Set<Path> out = new HashSet<>();
        for (Path dir : dirs) {
            if (!Files.exists(dir)) continue;
            try (Stream<Path> s = Files.list(dir)) { s.forEach(out::add); }
        }
        return out;
    }

    private static KarateExecutor.ExecutionResult rerun(String script) {
        return new KarateExecutor(KarateExecutor.ExecutorConfig.realRun()
                .executeTimeoutSeconds(60).connectTimeoutMs(2000).readTimeoutMs(3000))
                .executeTest(script, "rerun", KarateExecutor.TestMode.EXECUTE);
    }

    // ════════════════════════════════════════════════════════════════════════

    @Test
    void everyEndpointMethodAndParamIsCoveredAndTheScriptPasses() throws Exception {
        Run r = run(new FakeLlm(t -> skeleton()), null, true);
        JsonNode f = r.metrics().path("finalScript");

        // 每個端點、每個方法
        assertEquals(6, f.path("endpointsTotal").asInt());
        assertEquals(6, f.path("endpointsCovered").asInt(), f.toString());
        for (String m : List.of("GET", "POST", "PUT", "DELETE"))
            assertEquals(f.path("methods").path(m + "_total").asInt(), f.path("methods").path(m + "_covered").asInt(), m);

        // 每個參數欄位，有合法值也有違規值，邊界值都在
        assertEquals(f.path("paramsTotal").asInt(), f.path("paramsInScript").asInt(), f.path("missingParams").toString());
        assertEquals(f.path("paramsTotal").asInt(), f.path("paramsWithValidValue").asInt(), f.toString());
        assertEquals(f.path("paramsThatCanBeViolated").asInt(), f.path("paramsWithInvalidValue").asInt(),
                f.path("paramsWithoutInvalidValue").toString());
        assertEquals(f.path("boundaryValuesTotal").asInt(), f.path("boundaryValuesCovered").asInt(),
                f.path("missedBoundaryValues").toString());

        // 語意：o1 只有 POST 回傳才知道，程式要從真實回應取得
        assertTrue(r.script().contains("| o1 "), r.script());
        assertFalse(r.script().contains("<oid>"), "骨架的參數名要統一成 Swagger 的\n" + r.script());

        // API 沒擋的違規值要留下記錄，不能當成正常的正向測試
        assertTrue(r.metrics().path("bLine").path("apiSuspects").toString().contains("limit"), r.metrics().toString());

        // 存下來的腳本實際跑一次，失敗的只能是 API 沒有拒絕的列
        KarateExecutor.ExecutionResult again = rerun(r.script());
        assertTrue(again.getScenariosFailed() > 0, "/search 沒有擋 limit，測試要找得到");
        TestFindings.onlyRejectionsTheApiDidNotMake(again);
        assertTrue(again.getScenariosPassed() > 15, again.getSummary());

        assertTrue(r.metrics().path("bLine").path("llmCalls").isMissingNode(), "B 線驗證不再自己呼叫 LLM");
        assertEquals(0, r.metrics().path("realRun").path("llmCalls").asInt());
    }

    @Test
    void bodyTypeErrorIsARealTestNotAScriptError() throws Exception {
        Run r = run(new FakeLlm(t -> skeleton()), null, true);
        assertTrue(r.script().matches("(?s).*And request \\{ \"qty\": <qty>, \"note\": \"<note>\" \\}.*"), r.script());
        assertTrue(r.script().contains("\"abc\""), "qty 的型別錯誤要是字串，JSON 才不會壞\n" + r.script());
    }

    @Test
    void aLineCallsLlmOnlyForWhatTheProgramCannotFix() throws Exception {
        String broken = skeleton().replace("    When method get\n    Then " + POS, "    When method get\n    Then " + POS + "\n  Not gherkin at all: {{{");
        FakeLlm llm = new FakeLlm(t -> t.contains("無法解析") ? skeleton() : broken);
        Run r = run(llm, null, true);

        JsonNode a = r.metrics().path("aLine");
        assertTrue(a.path("llmCalls").asInt() >= 1, a.toString());
        int first = a.path("problemsPerIteration").get(0).asInt();
        int last = a.path("problemsPerIteration").get(a.path("problemsPerIteration").size() - 1).asInt();
        assertTrue(first > 0 && last == 0, "每一輪問題要變少，最後通過：" + a);
    }

    @Test
    void aLineProgramFixesDoNotNeedLlm() throws Exception {
        // 有 Examples 卻寫成 Scenario:、斷言不是全集、不存在的端點，程式都能修
        String messy = skeleton().replace("Scenario Outline: Get order", "Scenario: Get order")
                + "";
        FakeLlm llm = new FakeLlm(t -> messy.replace("```\n", "  Scenario: Ghost\n    Given path '/ghost'\n    When method get\n    Then status 200\n```\n"));
        Run r = run(llm, null, true);
        JsonNode a = r.metrics().path("aLine");
        assertEquals(0, a.path("llmCalls").asInt(), a.toString());
        assertFalse(r.script().contains("/ghost"));
    }

    @Test
    void realRunUsesLlmOnlyForWhatTheProgramCannotFix() throws Exception {
        String withBodyCheck = skeleton().replace("Then " + POS + "\n```", "Then " + POS + "\n    And match response.up == false\n```");
        FakeLlm llm = new FakeLlm(t -> {
            if (!t.contains("修正專家")) return withBodyCheck;
            int a = t.indexOf("```karate"), b = t.lastIndexOf("```");
            return t.substring(a, b + 3).replace("response.up == false", "response.up == true");
        });
        Run r = run(llm, null, true);

        JsonNode real = r.metrics().path("realRun");
        assertEquals(1, real.path("llmCalls").asInt(), real.toString());
        assertTrue(r.script().contains("response.up == true"), r.script());
        TestFindings.onlyRejectionsTheApiDidNotMake(rerun(r.script()));
    }

    @Test
    void ablationSwitchTurnsTheAgentOff() throws Exception {
        AtomicInteger agentCalls = new AtomicInteger();
        dev.langchain4j.model.chat.ChatModel agent = new dev.langchain4j.model.chat.ChatModel() {
            @Override
            public dev.langchain4j.model.chat.response.ChatResponse doChat(ChatRequest request) {
                agentCalls.incrementAndGet();
                return dev.langchain4j.model.chat.response.ChatResponse.builder().aiMessage(AiMessage.from("完成")).build();
            }
        };

        Run off = run(new FakeLlm(t -> skeleton()), agent, false);
        assertEquals(0, agentCalls.get());
        assertFalse(off.metrics().path("config").path("agentB").asBoolean());

        Run on = run(new FakeLlm(t -> skeleton()), agent, true);
        assertTrue(agentCalls.get() > 0);
        assertTrue(on.metrics().path("config").path("agentB").asBoolean());
    }

    // ── 元件 ───────────────────────────────────────────────────────────────

    @Test
    void verifierFindsRealValuesWithoutLlm() {
        SwaggerSpec spec = SwaggerSpec.parse(swagger());
        ParamTable table = new ParamAgent(null).generate(swagger(),
                new SwaggerConstraintAnalyzer().decideStrategies(swagger()), "", "", null);
        ParamHttpVerifier.Report report = new ParamHttpVerifier(spec, base).verify(table);

        assertTrue(report.table.find("GET /orders/{id}", TestRow.POSITIVE).stream()
                .anyMatch(x -> "o1".equals(x.values().get("id"))), report.table.summary());
        // 負向列的其他參數要是真實值，才是真的測到那個參數
        assertTrue(report.table.find("GET /orders/{id}", TestRow.NEG_4XX).stream()
                .anyMatch(x -> "o1".equals(x.values().get("id")) && "yes".equals(x.values().get("verbose"))),
                report.table.find("GET /orders/{id}", TestRow.NEG_4XX).toString());
        // DELETE 的正向列是先建立再刪除
        assertTrue(report.table.find("DELETE /orders/{id}", TestRow.POSITIVE).stream()
                .allMatch(x -> x.values().containsKey(SpecialValues.FIXTURE)));
        assertTrue(report.table.find("GET /search", TestRow.NEG_ACCEPTED).isEmpty(), "預期不依實際回應改變");
    }

    @Test
    void verifierKeepsRowsAndReportsAuthAndUnreachableApis() {
        ParamTable table = new ParamAgent(null).generate(swagger(),
                new SwaggerConstraintAnalyzer().decideStrategies(swagger()), "", "", null);

        ParamHttpVerifier.Report noUrl = new ParamHttpVerifier(SwaggerSpec.parse(swagger()), null).verify(table);
        assertTrue(noUrl.skipped);
        assertEquals(table.size(), noUrl.table.size());
    }

    @Test
    void statusRepairKeepsExpectationsAndReportsTheDifference() {
        String script = "Feature: t\n\nBackground:\n  * url '" + base + "'\n\n"
                + "  Scenario Outline: get order\n    Given path '/orders/<id>'\n    When method get\n    Then " + POS
                + "\n    Examples:\n      | id |\n      | o1 |\n      | nope |\n";
        KarateExecutor.ExecutionResult first = rerun(script);
        assertEquals(1, first.getScenariosFailed());

        ScriptStatusRepair.Result fixed = ScriptStatusRepair.repair(script, first.getScenarioRecords());
        assertFalse(fixed.changed(), fixed.content);
        assertEquals(script, fixed.content);
        assertTrue(fixed.unresolved.get(0).contains("預期接受"), fixed.unresolved.toString());
    }

    @Test
    void statusRepairLeavesAuthAndStateProblemsAlone() {
        KarateExecutor.ExecutionResult run = rerun("Feature: t\n\nBackground:\n  * url '" + base + "'\n\n"
                + "  Scenario: gone\n    Given path '/orders/nope'\n    When method delete\n    Then " + POS + "\n");
        ScriptStatusRepair.Result r = ScriptStatusRepair.repair("  Scenario: gone\n    Given path '/orders/nope'\n    When method delete\n    Then " + POS + "\n",
                run.getScenarioRecords());
        assertFalse(r.changed(), "DELETE 回 404 可能是資料狀態，不能把斷言改成 4xx");
        assertEquals(1, r.unresolved.size(), r.unresolved.toString());
    }

    @Test
    void realPetstoreSpecMergesIntoAValidScriptCoveringEveryEndpoint() throws Exception {
        String petstore = Files.readString(Paths.get("src/test/resources", "petstore_swagger.json"));
        SwaggerSpec spec = SwaggerSpec.parse(petstore);
        ParamTable table = new ParamAgent(null).generate(petstore,
                new SwaggerConstraintAnalyzer().decideStrategies(petstore), "", "", null);

        String merged = SkeletonMerger.merge("Feature: p\n\nBackground:\n    * url 'http://localhost'\n", table, spec).content;

        KarateExecutor.ExecutionResult dry = new KarateExecutor(KarateExecutor.ExecutorConfig.standardCheck())
                .executeTest(merged, "petstore", KarateExecutor.TestMode.DRY_RUN);
        assertTrue(dry.isSyntaxValid(), dry.getSyntaxErrors().toString());

        Map<String, Object> m = RunMetrics.analyzeScript(merged, spec);
        assertEquals(spec.endpoints().size(), m.get("endpointsCovered"), m.toString());
        assertEquals(m.get("paramsTotal"), m.get("paramsInScript"), m.get("missingParams").toString());
        // PUT /user/{username} 的路徑參數和 body 欄位同名，一列放不下兩個值，body 的空字串測不到
        for (Object missed : (List<?>) m.get("missedBoundaryValues"))
            assertTrue(missed.toString().contains("/user/{username} username"), missed.toString());
        System.out.println("petstore: " + m.get("endpointsCovered") + " 端點, " + m.get("paramsTotal") + " 參數, "
                + table.size() + " 列, " + m.get("methods"));
    }

    @Test
    void metricsReportMissingParamsAndBoundaries() {
        SwaggerSpec spec = SwaggerSpec.parse(swagger());
        Map<String, Object> m = RunMetrics.analyzeScript("Feature: t\n  Scenario: h\n    Given path '/health'\n    When method get\n", spec);
        assertEquals(1, m.get("endpointsCovered"));
        assertEquals(0, m.get("paramsInScript"));
        assertTrue(m.get("missingParams").toString().contains("POST /orders qty"), m.toString());
        assertTrue(m.get("missedBoundaryValues").toString().contains("qty=100"), m.toString());
    }
}
