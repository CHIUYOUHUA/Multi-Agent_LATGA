package Karate;

import Karate.agent.ParamTools;
import Karate.tools.*;
import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Swagger 沒寫的參數：Agent 可以提出，但要真實 API 有證據才算，值也要照同一套規則。 */
class AgentDeclaredParamTest {

    /** Swagger 只寫了 name；API 其實還要 size（1~10），GET 還有 limit（1~5）。 */
    private static final String SWAGGER = """
            {"openapi":"3.0.0","servers":[{"url":"http://placeholder"}],"paths":{
              "/things":{
                "get":{"responses":{"200":{"description":"ok"}}},
                "post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object","required":["name"],
                  "properties":{"name":{"type":"string","minLength":1,"maxLength":20}}}}}},
                  "responses":{"201":{"description":"ok"},"400":{"description":"bad"}}}},
              "/things/{id}":{"parameters":[{"name":"id","in":"path","required":true,"schema":{"type":"integer","minimum":1}}],
                "delete":{"responses":{"204":{"description":"ok"},"404":{"description":"no"}}}}}}
            """;

    private HttpServer server;
    private String base;
    private final Map<Integer, String> things = new ConcurrentHashMap<>();
    private final AtomicInteger nextId = new AtomicInteger(100);

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/things", this::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void reply(HttpExchange x, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().add("Content-Type", "application/json");
        x.sendResponseHeaders(status, status == 204 ? -1 : b.length);
        if (status != 204) x.getResponseBody().write(b);
        x.close();
    }

    private static String field(String body, String name) {
        var m = java.util.regex.Pattern.compile("\"" + name + "\"\\s*:\\s*\"?([^\",}]*)\"?").matcher(body);
        return m.find() ? m.group(1) : null;
    }

    private void handle(HttpExchange x) throws IOException {
        String[] parts = x.getRequestURI().getPath().split("/");
        String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String method = x.getRequestMethod();
        if (parts.length > 2) {
            int id = parts[2].matches("\\d{1,9}") ? Integer.parseInt(parts[2]) : -1;
            if (id < 1) { reply(x, 400, "{}"); return; }
            if (things.remove(id) == null) { reply(x, 404, "{}"); return; }
            reply(x, 204, "");
            return;
        }
        if (method.equals("GET")) {
            String q = x.getRequestURI().getRawQuery();
            if (q != null && q.contains("limit=")) {
                String v = q.replaceAll(".*limit=([^&]*).*", "$1");
                if (!v.matches("[1-5]")) { reply(x, 400, "{\"error\":\"bad limit\"}"); return; }
            }
            reply(x, 200, "[]");
            return;
        }
        String name = field(body, "name");
        String size = field(body, "size");
        if (name == null || name.isBlank() || name.length() > 20 || name.contains("'") || name.contains("<")) { reply(x, 400, "{\"error\":\"name\"}"); return; }
        if (size == null) { reply(x, 400, "{\"error\":\"size is required\"}"); return; }
        if (!size.matches("\\d+") || Integer.parseInt(size) < 1 || Integer.parseInt(size) > 10) { reply(x, 400, "{\"error\":\"size\"}"); return; }
        int id = nextId.getAndIncrement();
        things.put(id, name);
        reply(x, 201, "{\"id\":" + id + "}");
    }

    private static ParamConstraint param(String name, String in, String type, Double min, Double max) {
        ParamConstraint p = new ParamConstraint(name, in, false, type, new ArrayList<>(), min, max, null, null, null, null, false, false, null, "evidence", false);
        p.agentDeclared = true;
        return p;
    }

    private ParamHttpVerifier.Report verify(SwaggerSpec spec, String swagger, DeclaredParam... declared) {
        ParamTable table = new ParamAgent(null).generate(swagger, new SwaggerConstraintAnalyzer().decideStrategies(swagger), "", "", null);
        for (DeclaredParam d : declared) table.declare(d);
        return new ParamHttpVerifier(spec, base).verify(table);
    }

    @Test
    void requiredParamMissingFromSwaggerIsConfirmedAndTestedByTheSameRules() {
        String swagger = SWAGGER.replace("http://placeholder", base);
        SwaggerSpec spec = SwaggerSpec.parse(swagger);
        ParamHttpVerifier.Report report = verify(spec, swagger,
                new DeclaredParam("POST /things", param("size", "body", "integer", 1.0, 10.0), null, "錯誤訊息 size is required"));

        assertEquals(1, report.paramsConfirmed.size(), report.paramsUnconfirmed.toString());
        assertTrue(spec.endpoint("POST /things").param("size").required, "少了它會被拒絕就是必填");
        List<String> accepted = report.table.find("POST /things", TestRow.POSITIVE).stream().map(r -> r.values().get("size")).toList();
        List<String> rejected = report.table.find("POST /things", TestRow.NEG_4XX).stream().map(r -> r.values().get("size")).toList();
        for (String v : List.of("1", "10")) assertTrue(accepted.contains(v), "邊界內：" + accepted);
        for (String v : List.of("0", "11")) assertTrue(rejected.contains(v), "邊界外：" + rejected);
        assertTrue(report.table.find("POST /things", TestRow.POSITIVE).stream().allMatch(r -> r.values().containsKey("size")
                || r.values().containsKey(SpecialValues.BODY)), "原本的列也要帶上必填參數");
    }

    @Test
    void optionalParamNeedsEvidenceNotJustA200() {
        String swagger = SWAGGER.replace("http://placeholder", base);
        SwaggerSpec spec = SwaggerSpec.parse(swagger);
        ParamHttpVerifier.Report report = verify(spec, swagger,
                new DeclaredParam("GET /things", param("limit", "query", "integer", 1.0, 5.0), null, "猜的"),
                new DeclaredParam("GET /things", param("ghost", "query", "integer", 1.0, 5.0), null, "亂編的"));

        assertEquals(1, report.paramsConfirmed.size(), report.paramsConfirmed.toString());
        assertTrue(report.paramsConfirmed.get(0).contains("limit"), report.paramsConfirmed.toString());
        assertTrue(report.paramsUnconfirmed.get(0).contains("ghost"), "API 忽略的參數不能算存在");
        assertNull(spec.endpoint("GET /things").param("ghost"));
        assertEquals(1, report.table.confirmed().size());
    }

    @Test
    void confirmedParamReachesTheScriptAndRunsButIsCountedSeparately() {
        String swagger = SWAGGER.replace("http://placeholder", base);
        SwaggerSpec spec = SwaggerSpec.parse(swagger);
        int before = (int) RunMetrics.analyzeScript("Feature: t\n", SwaggerSpec.parse(swagger)).get("paramsTotal");
        ParamHttpVerifier.Report report = verify(spec, swagger,
                new DeclaredParam("POST /things", param("size", "body", "integer", 1.0, 10.0), null, "錯誤訊息"));

        // 流程裡每個步驟都重新解析 Swagger，要靠 withConfirmed 拿到確認過的參數
        SwaggerSpec merged = SwaggerSpec.parse(swagger).withConfirmed(report.table.confirmed());
        String skeleton = "Feature: t\n\n  Background:\n    * url '" + base + "'\n\n  Scenario Outline: create\n    Given path '/things'\n"
                + "    And request { \"name\": \"<name>\" }\n    When method post\n    Then match [200, 201, 202, 204] contains responseStatus\n"
                + "    Examples:\n      | name |\n      | a |\n";
        String script = SkeletonMerger.merge(skeleton, report.table, merged).content;
        assertTrue(script.contains("\"size\": <size>"), script);
        String cleaned = new KarateScriptFixer().fixFormatOnly(StateCleanup.applyToScript(script, merged)).getFixedContent();

        KarateExecutor.ExecutionResult run = new KarateExecutor(KarateExecutor.ExecutorConfig.realRun()
                .executeTimeoutSeconds(60).connectTimeoutMs(2000).readTimeoutMs(3000))
                .executeTest(cleaned, "declared", KarateExecutor.TestMode.EXECUTE);
        TestFindings.onlyRejectionsTheApiDidNotMake(run);
        // API 沒有其他資料時，驗證刻意留 1 筆給腳本用（會記在 unresolved），除此之外不能留下測試資料
        assertTrue(things.size() <= 1, "不能留下測試資料：" + things);
        if (!things.isEmpty())
            assertTrue(report.unresolved.stream().anyMatch(u -> u.contains("留下 1 筆測試資料")), "留下的資料要回報：" + report.unresolved);

        Map<String, Object> m = RunMetrics.analyzeScript(script, merged);
        assertEquals(before, m.get("paramsTotal"), "Swagger 的參數總數不能變");
        List<?> agent = (List<?>) m.get("agentParams");
        assertEquals(1, agent.size(), m.toString());
        assertEquals(true, ((Map<?, ?>) agent.get(0)).get("hasInvalidValue"));
    }

    @Test
    void wrongSwaggerParamCanBeReplaced() {
        String swagger = SWAGGER.replace("http://placeholder", base).replace("\"required\":[\"name\"]", "\"required\":[\"title\"]")
                .replace("\"properties\":{\"name\":", "\"properties\":{\"title\":");
        SwaggerSpec spec = SwaggerSpec.parse(swagger);
        ParamConstraint name = param("name", "body", "string", null, null);
        ParamHttpVerifier.Report report = verify(spec, swagger,
                new DeclaredParam("POST /things", name, "title", "錯誤訊息"),
                new DeclaredParam("POST /things", param("size", "body", "integer", 1.0, 10.0), null, "錯誤訊息"));

        assertEquals(2, report.paramsConfirmed.size(), report.paramsUnconfirmed + " " + report.unresolved);
        assertNull(spec.endpoint("POST /things").param("title"));
        assertTrue(report.table.find("POST /things", TestRow.POSITIVE).stream().noneMatch(r -> r.values().containsKey("title")));
    }

    @Test
    void withoutHttpNothingIsConfirmed() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER);
        ParamTable table = new ParamTable();
        table.declare(new DeclaredParam("GET /things", param("limit", "query", "integer", 1.0, 5.0), null, "猜的"));
        ParamHttpVerifier.Report report = new ParamHttpVerifier(spec, null).verify(table);
        assertTrue(report.skipped);
        assertTrue(report.table.confirmed().isEmpty());
        assertEquals(1, report.paramsUnconfirmed.size(), "沒有 HTTP 就是未確認");
    }

    @Test
    void toolsCheckTheDeclarationAndUseTheSameCandidateRules() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER.replace("http://placeholder", base));
        ParamTools tools = new ParamTools(spec, spec.endpoint("POST /things"), false, false, 5, 5);

        assertTrue(tools.declareParam("{\"name\":\"size\",\"in\":\"body\",\"type\":\"integer\"}").startsWith("ERROR"), "沒有依據不能提出");
        assertTrue(tools.declareParam("{\"name\":\"size\",\"in\":\"path\",\"type\":\"integer\",\"evidence\":\"x\"}").startsWith("ERROR"));
        String ok = tools.declareParam("{\"name\":\"size\",\"in\":\"body\",\"type\":\"integer\",\"minimum\":1,\"maximum\":10,\"evidence\":\"size is required\"}");
        assertTrue(ok.contains("BVA"), ok);
        assertEquals(1, tools.declared().size());
        assertTrue(tools.findCandidates("size").contains("BVA"), "提出後一樣可以用找值的工具");
        assertEquals("VALID", tools.checkValue("size", "10"));

        ParamTools delete = new ParamTools(spec, spec.endpoint("DELETE /things/{id}"), false, false, 5, 5);
        assertTrue(delete.declareParam("{\"name\":\"force\",\"in\":\"query\",\"evidence\":\"x\"}").startsWith("ERROR"));
        assertTrue(delete.probeRequest("{\"path\":{\"id\":\"1\"}}").startsWith("ERROR"), "DELETE 不能試探");
    }

    private static final String DECLARE_SIZE = "{\"name\":\"size\",\"in\":\"body\",\"type\":\"integer\",\"minimum\":1,\"maximum\":10,\"evidence\":\"size is required\"}";

    private static String rowsJson(String cls, String field, String value, String violated) {
        return "[{\"class\":\"" + cls + "\",\"values\":{\"" + field + "\":\"" + value + "\"},\"violated\":\"" + violated + "\",\"source\":\"llm\"}]";
    }

    @Test
    void agentRowsForADeclaredParamFollowThePositiveAndNegativeRules() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER.replace("http://placeholder", base));
        ParamTools tools = new ParamTools(spec, spec.endpoint("POST /things"), false, false, 5, 5);
        assertTrue(tools.submitRows(rowsJson("POSITIVE", "size", "7", "")).contains("不在這個端點裡"), "沒提出的參數不能用");

        tools.declareParam(DECLARE_SIZE);
        assertTrue(tools.submitRows(rowsJson("POSITIVE", "size", "99", "")).contains("POSITIVE 不能違反約束"));
        assertTrue(tools.submitRows(rowsJson("NEG_4XX", "size", "7", "太大")).contains("不是 NEG_4XX"), "負向的值一定要違反約束");
        assertTrue(tools.submitRows(rowsJson("POSITIVE", "size", "7", "")).contains("接受 1 列"));
        assertTrue(tools.submitRows(rowsJson("NEG_4XX", "size", "25", "太大")).contains("接受 1 列"));

        assertEquals(2, tools.declared().get(0).agentRows().size());
        assertTrue(tools.rows().isEmpty(), "確認存在之前不能進參數表");
        assertNull(spec.endpoint("POST /things").param("size"), "檢查完要把端點還原");
    }

    @Test
    void agentRowsSurviveOnlyWhenTheParamIsConfirmed() {
        String swagger = SWAGGER.replace("http://placeholder", base);
        SwaggerSpec spec = SwaggerSpec.parse(swagger);
        SwaggerSpec agentSpec = SwaggerSpec.parse(swagger);
        ParamTools tools = new ParamTools(agentSpec, agentSpec.endpoint("POST /things"), false, false, 5, 5);
        tools.declareParam(DECLARE_SIZE);
        tools.submitRows(rowsJson("POSITIVE", "size", "7", ""));
        tools.submitRows(rowsJson("NEG_4XX", "size", "25", "太大"));

        ParamHttpVerifier.Report report = verify(spec, swagger, tools.declared().get(0));
        assertEquals(1, report.paramsConfirmed.size(), report.paramsUnconfirmed.toString());
        assertTrue(report.table.find("POST /things", TestRow.POSITIVE).stream().anyMatch(r -> "7".equals(r.values().get("size"))), "Agent 想的合法值要留下");
        assertTrue(report.table.find("POST /things", TestRow.NEG_4XX).stream().anyMatch(r -> "25".equals(r.values().get("size"))), "Agent 想的違規值要留下");

        String getSwagger = swagger;
        SwaggerSpec ghostSpec = SwaggerSpec.parse(getSwagger);
        ParamTools ghost = new ParamTools(ghostSpec, ghostSpec.endpoint("GET /things"), false, false, 5, 5);
        ghost.declareParam("{\"name\":\"ghost\",\"in\":\"query\",\"type\":\"integer\",\"minimum\":1,\"maximum\":5,\"evidence\":\"猜的\"}");
        ghost.submitRows(rowsJson("POSITIVE", "ghost", "3", ""));
        ParamHttpVerifier.Report unconfirmed = verify(SwaggerSpec.parse(getSwagger), getSwagger, ghost.declared().get(0));
        assertTrue(unconfirmed.table.find("GET /things", TestRow.POSITIVE).stream().noneMatch(r -> r.values().containsKey("ghost")), "沒有證據的參數，Agent 的列也不能留下");
    }

    @Test
    void hintsComeFromOtherEndpointsResponsesAndErrors() {
        things.put(1, "a");
        server.createContext("/rich", x -> reply(x, 200, "[{\"id\":1,\"color\":\"red\",\"owner\":{\"nick\":\"z\"}}]"));
        String swagger = """
                {"openapi":"3.0.0","servers":[{"url":"BASE"}],"paths":{
                  "/rich":{"get":{"responses":{"200":{"description":"ok"}}},
                    "post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object","properties":{"name":{"type":"string"}}}}}},"responses":{"201":{"description":"ok"}}}},
                  "/things":{"post":{"responses":{"201":{"description":"ok"}}}}}}
                """.replace("BASE", base);
        SwaggerSpec spec = SwaggerSpec.parse(swagger);
        String rich = new ParamTools(spec, spec.endpoint("GET /rich"), false, false, 5, 5).findParamHints();
        assertTrue(rich.contains("color") && rich.contains("owner.nick"), "回應的欄位是線索：" + rich);
        assertTrue(rich.contains("POST /rich 的 name"), "同資源其他端點的參數是線索：" + rich);
        String error = new ParamTools(spec, spec.endpoint("POST /things"), false, false, 5, 5).findParamHints();
        assertTrue(error.contains("name"), "空請求的錯誤訊息是線索：" + error);
        assertEquals(1, things.size());
    }

    @Test
    void customPromptReachesTheAgentButValuesStillFollowTheRules() {
        String swagger = SWAGGER.replace("http://placeholder", base);
        // 附加指令要 Agent 送違反約束的正向值，還是會被擋下
        String submit = "{\"rowsJson\":" + new com.fasterxml.jackson.databind.node.TextNode(
                "[{\"class\":\"POSITIVE\",\"values\":{\"name\":\"" + "a".repeat(21) + "\"},\"source\":\"llm\"}]") + "}";
        ParamAgentTest.ScriptedModel model = new ParamAgentTest.ScriptedModel().callTool("submitRows", submit).say("完成");
        new ParamAgent(model).generate(swagger, new SwaggerConstraintAnalyzer().decideStrategies(swagger), "", "", "請用很長的名稱");
        assertTrue(model.requests.get(0).messages().toString().contains("請用很長的名稱"), "Agent 要看到附加指令");
        assertTrue(model.toolResults().get(0).contains("POSITIVE 不能違反約束"), "附加指令不能放寬規則：" + model.toolResults());
    }

    @Test
    void probeShowsTheErrorAndLeavesNoData() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER.replace("http://placeholder", base));
        ParamTools tools = new ParamTools(spec, spec.endpoint("POST /things"), false, false, 5, 5);
        assertTrue(tools.probeRequest("{\"body\":{\"name\":\"a\"}}").contains("size is required"));
        assertTrue(tools.probeRequest("{\"body\":{\"name\":\"a\",\"size\":1}}").startsWith("status=201"));
        assertTrue(things.isEmpty(), "試探建立的資料要刪掉：" + things);
    }
}
