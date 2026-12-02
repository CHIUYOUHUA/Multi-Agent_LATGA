package Karate;

import Karate.tools.*;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 名稱不能重複的 API：測試留下的資料會讓下一列回 409，要驗證不會發生。 */
class StateCleanupTest {

    private static final String SWAGGER = """
            {"openapi":"3.0.0","servers":[{"url":"http://placeholder"}],"paths":{
              "/things":{"get":{"responses":{"200":{"description":"ok"}}},
                "post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object","required":["name"],
                  "properties":{"name":{"type":"string","minLength":1,"maxLength":20},"size":{"type":"integer","minimum":0,"maximum":9}}}}}},
                  "responses":{"201":{"description":"ok"},"400":{"description":"bad"},"409":{"description":"dup"}}}},
              "/things/{id}":{"parameters":[{"name":"id","in":"path","required":true,"schema":{"type":"integer","minimum":1}}],
                "get":{"responses":{"200":{"description":"ok"},"404":{"description":"no"}}},
                "put":{"requestBody":{"content":{"application/json":{"schema":{"type":"object","required":["name"],
                  "properties":{"name":{"type":"string","minLength":1,"maxLength":20}}}}}},
                  "responses":{"200":{"description":"ok"},"400":{"description":"bad"},"404":{"description":"no"}}},
                "delete":{"responses":{"204":{"description":"ok"},"404":{"description":"no"}}}}}}
            """;

    private HttpServer server;
    private String base;
    private final Map<Integer, String> things = new ConcurrentHashMap<>();
    private final AtomicInteger nextId = new AtomicInteger(100);
    private final AtomicInteger conflicts = new AtomicInteger();
    /** 接下來幾次 DELETE 回 500、不刪資料 */
    private final AtomicInteger failingDeletes = new AtomicInteger();

    @BeforeEach
    void start() throws IOException {
        things.put(1, "seed-one");
        things.put(2, "seed-two");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/things", this::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static String name(String body) {
        var m = java.util.regex.Pattern.compile("\"name\"\\s*:\\s*\"([^\"]*)\"").matcher(body);
        return m.find() ? m.group(1) : null;
    }

    private void reply(HttpExchange x, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().add("Content-Type", "application/json");
        x.sendResponseHeaders(status, status == 204 ? -1 : b.length);
        if (status != 204) x.getResponseBody().write(b);
        x.close();
    }

    private void handle(HttpExchange x) throws IOException {
        String method = x.getRequestMethod();
        String[] parts = x.getRequestURI().getPath().split("/");
        String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if (parts.length == 2) {
            if (method.equals("GET")) {
                StringBuilder sb = new StringBuilder("[");
                things.keySet().forEach(k -> sb.append(sb.length() > 1 ? "," : "").append("{\"id\":").append(k).append("}"));
                reply(x, 200, sb + "]");
                return;
            }
            String n = name(body);
            if (n == null || n.isBlank() || n.length() > 20) { reply(x, 400, "{}"); return; }
            if (things.containsValue(n)) { conflicts.incrementAndGet(); reply(x, 409, "{}"); return; }
            int id = nextId.getAndIncrement();
            things.put(id, n);
            reply(x, 201, "{\"id\":" + id + ",\"name\":\"" + n + "\"}");
            return;
        }
        int id;
        try {
            id = Integer.parseInt(parts[2]);
        } catch (NumberFormatException e) {
            reply(x, 400, "{}");
            return;
        }
        if (!things.containsKey(id)) { reply(x, 404, "{}"); return; }
        switch (method) {
            case "DELETE" -> {
                if (failingDeletes.getAndUpdate(n -> Math.max(0, n - 1)) > 0) { reply(x, 500, "{}"); return; }
                things.remove(id);
                reply(x, 204, "");
            }
            case "PUT" -> {
                String n = name(body);
                if (n == null || n.isBlank() || n.length() > 20) { reply(x, 400, "{}"); return; }
                // 和真實 API 一樣不接受多餘欄位：GET 回來的 id 原封不動 PUT 回去會被拒絕，還原時要只送 PUT 定義的欄位
                if (body.contains("\"id\"")) { reply(x, 400, "{\"error\":\"unknown field id\"}"); return; }
                things.put(id, n);
                reply(x, 200, "{\"id\":" + id + ",\"name\":\"" + n + "\"}");
            }
            default -> reply(x, 200, "{\"id\":" + id + ",\"name\":\"" + things.get(id) + "\"}");
        }
    }

    private ParamHttpVerifier.Report verify(SwaggerSpec spec, String swagger) {
        ParamTable table = new ParamAgent(null).generate(swagger, new SwaggerConstraintAnalyzer().decideStrategies(swagger), "", "", null);
        return new ParamHttpVerifier(spec, base).verify(table);
    }

    @Test
    void verifierKeepsExistingDataAndNoRowIsBlamedForAConflict() {
        String swagger = SWAGGER.replace("http://placeholder", base);
        SwaggerSpec spec = SwaggerSpec.parse(swagger);
        ParamHttpVerifier.Report report = verify(spec, swagger);

        assertEquals("seed-one", things.get(1), "改過的要還原");
        assertEquals("seed-two", things.get(2), "改過的要還原");
        assertEquals(0, conflicts.get(), "每一列都用相同的典型名稱，不能互相撞名");
        assertTrue(report.table.find("POST /things", TestRow.POSITIVE).size() >= 5,
                report.table.find("POST /things", TestRow.NEG_4XX).toString());
    }

    @Test
    void positiveDeleteOnlyTargetsResourcesMadeForIt() {
        String swagger = SWAGGER.replace("http://placeholder", base);
        ParamHttpVerifier.Report report = verify(SwaggerSpec.parse(swagger), swagger);

        List<TestRow> rows = report.table.find("DELETE /things/{id}", TestRow.POSITIVE);
        assertFalse(rows.isEmpty());
        for (TestRow r : rows) {
            assertFalse(r.values().containsKey("id"), "要刪的是腳本自己建立的資料，不是固定的 id：" + r.values());
            assertTrue(r.values().containsKey(SpecialValues.FIXTURE), r.values().toString());
        }
        assertEquals(Map.of(1, "seed-one", 2, "seed-two"), Map.copyOf(things), "API 原本的資料要留著，也不能留下別的資料");
    }

    @Test
    void normalIdIsARealIdAndNotTheBoundaryValue() {
        String swagger = SWAGGER.replace("http://placeholder", base);
        ParamHttpVerifier.Report report = verify(SwaggerSpec.parse(swagger), swagger);
        List<String> accepted = report.table.find("GET /things/{id}", TestRow.POSITIVE).stream().map(r -> r.values().get("id")).toList();
        assertTrue(accepted.contains("1"), "下邊界：" + accepted);
        assertTrue(accepted.contains("2"), "正常值要是另一個真實的 id：" + accepted);
        List<String> rejected = report.table.find("GET /things/{id}", TestRow.NEG_4XX).stream().map(r -> r.values().get("id")).toList();
        assertFalse(rejected.contains(ParamCandidateFinder.typical(SwaggerSpec.parse(swagger).endpoint("GET /things/{id}").param("id"))),
                "正常值的佔位不是要測的不存在資源：" + rejected);
    }

    @Test
    void idsFromAnotherResourceAreNotUsed() {
        String swagger = SWAGGER.replace("http://placeholder", base).replace("\"paths\":{",
                "\"paths\":{\"/others\":{\"get\":{\"responses\":{\"200\":{\"description\":\"ok\"}}}},");
        server.createContext("/others", x -> reply(x, 200, "[{\"id\":777}]"));
        ParamHttpVerifier.Report report = verify(SwaggerSpec.parse(swagger), swagger);
        for (TestRow r : report.table.find("GET /things/{id}", TestRow.POSITIVE))
            assertNotEquals("777", r.values().get("id"), report.table.find("GET /things/{id}", TestRow.POSITIVE).toString());
    }

    @Test
    void deleteScenariosRunLast() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER.replace("http://placeholder", base));
        ParamTable table = new ParamTable();
        table.add(new TestRow("DELETE /things/{id}", TestRow.POSITIVE, Map.of("id", "1"), "", "program", false));
        table.add(new TestRow("GET /things/{id}", TestRow.POSITIVE, Map.of("id", "1"), "", "program", false));
        table.add(new TestRow("POST /things", TestRow.POSITIVE, Map.of("name", "' OR 1=1"), "", "program", false));
        String script = SkeletonMerger.merge("Feature: t\n\n  Background:\n    * url 'http://x'\n", table, spec).content;
        int delete = script.indexOf("method delete");
        assertTrue(delete > script.indexOf("method get") && delete > script.indexOf("method post"), script);
    }

    @Test
    void repeatedRealRunsGiveTheSameResult() {
        String swagger = SWAGGER.replace("http://placeholder", base);
        SwaggerSpec spec = SwaggerSpec.parse(swagger);
        String script = "Feature: t\n\n  Background:\n    * url '" + base + "'\n\n"
                + "  Scenario Outline: update\n    Given path '/things/<id>'\n    And request { \"name\": \"<name>\" }\n    When method put\n"
                + "    Then match [200, 201, 202, 204] contains responseStatus\n    Examples:\n      | id | name |\n      | 1 | changed |\n      | 2 | changed |\n";
        String cleaned = new KarateScriptFixer().fixFormatOnly(StateCleanup.applyToScript(script, spec)).getFixedContent();
        KarateExecutor executor = new KarateExecutor(KarateExecutor.ExecutorConfig.realRun()
                .executeTimeoutSeconds(30).connectTimeoutMs(2000).readTimeoutMs(3000));
        for (int round = 0; round < 2; round++) {
            KarateExecutor.ExecutionResult run = executor.executeTest(cleaned, "put" + round, KarateExecutor.TestMode.EXECUTE);
            assertEquals(0, run.getScenariosFailed(), KarateLogDigest.from(run).toPromptText(2000) + "\n" + cleaned);
            assertEquals("seed-one", things.get(1), "PUT 改過的要改回來：" + cleaned);
            assertEquals("seed-two", things.get(2));
        }
    }

    @Test
    void realRunDeletesWhatEachScenarioCreated() {
        String swagger = SWAGGER.replace("http://placeholder", base);
        SwaggerSpec spec = SwaggerSpec.parse(swagger);
        String script = "Feature: t\n\n  Background:\n    * url '" + base + "'\n\n  Scenario Outline: create\n    Given path '/things'\n"
                + "    And request { \"name\": \"<name>\" }\n    When method post\n    Then match [200, 201, 202, 204] contains responseStatus\n"
                + "    Examples:\n      | name |\n      | same |\n      | same |\n      | same |\n";
        String cleaned = new KarateScriptFixer().fixFormatOnly(StateCleanup.applyToScript(script, spec)).getFixedContent();

        KarateExecutor.ExecutionResult run = new KarateExecutor(KarateExecutor.ExecutorConfig.realRun()
                .executeTimeoutSeconds(30).connectTimeoutMs(2000).readTimeoutMs(3000))
                .executeTest(cleaned, "cleanup", KarateExecutor.TestMode.EXECUTE);

        assertEquals(0, run.getScenariosFailed(), KarateLogDigest.from(run).toPromptText(2000) + "\n" + cleaned);
        assertEquals(3, run.getScenariosPassed(), run.getSummary());
        assertEquals(Map.of(1, "seed-one", 2, "seed-two"), Map.copyOf(things));
        for (KarateExecutor.ScenarioRecord r : run.getScenarioRecords()) {
            List<KarateExecutor.HttpCallRecord> calls = r.getCalls();
            assertEquals(201, calls.get(calls.size() - 1).getStatus(), "清理的請求不能蓋掉這一列的結果");
        }
    }

    @Test
    void fixtureIsRemovedWhenTheDeleteStepFails() {
        String swagger = SWAGGER.replace("http://placeholder", base);
        SwaggerSpec spec = SwaggerSpec.parse(swagger);
        ParamTable table = new ParamTable();
        table.add(new TestRow("DELETE /things/{id}", TestRow.POSITIVE, Map.of(SpecialValues.FIXTURE, "{\"name\":\"fixture1\"}"), "", "real_api", false));
        String merged = SkeletonMerger.merge("Feature: t\n\n  Background:\n    * url '" + base + "'\n", table, spec).content;
        String cleaned = new KarateScriptFixer().fixFormatOnly(StateCleanup.applyToScript(merged, spec)).getFixedContent();
        KarateExecutor executor = new KarateExecutor(KarateExecutor.ExecutorConfig.realRun()
                .executeTimeoutSeconds(30).connectTimeoutMs(2000).readTimeoutMs(3000));

        // 第一次 DELETE 回 500：這一列失敗，但建立的 fixture1 要被清掉
        failingDeletes.set(1);
        KarateExecutor.ExecutionResult first = executor.executeTest(cleaned, "fixture0", KarateExecutor.TestMode.EXECUTE);
        assertEquals(1, first.getScenariosFailed(), first.getSummary() + "\n" + cleaned);
        assertFalse(things.containsValue("fixture1"), "DELETE 失敗時建立的資料要清掉：" + things + "\n" + cleaned);

        // 第二次執行不能因為名稱重複回 409
        KarateExecutor.ExecutionResult second = executor.executeTest(cleaned, "fixture1", KarateExecutor.TestMode.EXECUTE);
        assertEquals(0, second.getScenariosFailed(), KarateLogDigest.from(second).toPromptText(2000) + "\n" + cleaned);
        assertEquals(0, conflicts.get());
        assertEquals(Map.of(1, "seed-one", 2, "seed-two"), Map.copyOf(things));
    }

    @Test
    void recordKeptForLaterEndpointsSurvivesDeleteVerification() {
        things.clear();
        String swagger = SWAGGER.replace("http://placeholder", base);
        ParamHttpVerifier.Report report = verify(SwaggerSpec.parse(swagger), swagger);

        assertFalse(report.table.find("DELETE /things/{id}", TestRow.POSITIVE).isEmpty(), report.unresolved.toString());
        // API 沒有其他資料：POST 留下的那一筆不能被 DELETE 的「先建立」刪掉
        assertEquals(1, things.size(), "留給後面端點的資料：" + things);
        assertTrue(report.unresolved.stream().anyMatch(u -> u.contains("留下 1 筆測試資料")), report.unresolved.toString());
    }

    @Test
    void scriptIsUnchangedWithoutADeleteEndpoint() {
        String noDelete = SWAGGER.replaceAll(",\\s*\"delete\":\\{[^}]*\\{[^}]*\\}[^}]*\\{[^}]*\\}[^}]*\\}\\}", "");
        SwaggerSpec spec = SwaggerSpec.parse(noDelete);
        assertNull(spec.endpoint("DELETE /things/{id}"), noDelete);
        String script = "Feature: t\n\n  Background:\n    * url 'http://x'\n";
        assertEquals(script, StateCleanup.applyToScript(script, spec));
    }
}
