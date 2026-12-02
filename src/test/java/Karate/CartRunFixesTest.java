package Karate;

import Karate.tools.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 用有陣列欄位的 API 實際跑過後找到的問題：腳本送的內容要和 HTTP 驗證相同，修復不能把問題蓋掉。 */
class CartRunFixesTest {

    private static final String SWAGGER = """
            {"openapi":"3.0.0","paths":{
              "/items":{"post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object","required":["name"],
                  "properties":{"name":{"type":"string","minLength":1,"maxLength":20},
                    "labels":{"type":"array","maxItems":5,"items":{"type":"string"}}}}}}},
                  "responses":{"201":{"description":"ok"},"400":{"description":"bad"}}}},
              "/items/{itemId}":{"parameters":[{"name":"itemId","in":"path","required":true,"schema":{"type":"integer","minimum":1}}],
                "delete":{"responses":{"204":{"description":"ok"},"404":{"description":"no"}}}}}}
            """;

    @Test
    void arrayFieldInSkeletonIsSentAsArrayLikeTheVerifierDoes() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER);
        ParamTable table = new ParamTable();
        table.add(new TestRow("POST /items", TestRow.POSITIVE, Map.of("name", "a", "labels", "x"), "", "program", false));
        table.add(new TestRow("POST /items", TestRow.POSITIVE, Map.of("name", "b", "labels", ""), "", "program", false));
        String skeleton = "Feature: t\n\n  Background:\n    * url 'http://x'\n\n  Scenario Outline: create\n    Given path '/items'\n"
                + "    And request { name: '<name>', labels: <labels> }\n    When method post\n    Then match [200, 201, 202, 204] contains responseStatus\n"
                + "    Examples:\n      | name | labels |\n      | a | b |\n";
        String script = SkeletonMerger.merge(skeleton, table, spec).content;
        assertTrue(script.contains("\"labels\": [\"<labels>\"]"), script);
        assertFalse(script.contains("labels: <labels>"), script);
    }

    @Test
    void repairDoesNotHideARejectedPositiveOutline() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/items", x -> {
            x.sendResponseHeaders(400, -1);
            x.close();
        });
        server.start();
        try {
            String script = "Feature: t\n\n  Background:\n    * url 'http://127.0.0.1:" + server.getAddress().getPort() + "'\n\n"
                    + "  Scenario Outline: create\n    Given path '/items'\n    And request { \"name\": \"<name>\" }\n    When method post\n"
                    + "    Then match [200, 201, 202, 204] contains responseStatus\n    Examples:\n      | name |\n      | a |\n      | b |\n";
            KarateExecutor.ExecutionResult run = new KarateExecutor(KarateExecutor.ExecutorConfig.realRun()
                    .executeTimeoutSeconds(30).connectTimeoutMs(2000).readTimeoutMs(3000))
                    .executeTest(script, "rejected", KarateExecutor.TestMode.EXECUTE);
            ScriptStatusRepair.Result r = ScriptStatusRepair.repair(script, run.getScenarioRecords());
            assertFalse(r.changed(), r.content);
            assertTrue(r.unresolved.stream().anyMatch(u -> u.contains("不改斷言")), r.unresolved.toString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void positiveDeleteCreatesItsOwnResourceInTheScript() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER);
        ParamTable table = new ParamTable();
        table.add(new TestRow("DELETE /items/{itemId}", TestRow.POSITIVE, Map.of(SpecialValues.FIXTURE, "{\"name\":\"fixture1\"}"), "", "real_api", false));
        String guessed = "Feature: t\n\n  Background:\n    * url 'http://x'\n\n  Scenario Outline: delete guessed\n    Given path '/items/<itemId>'\n"
                + "    When method delete\n    Then match [200, 201, 202, 204] contains responseStatus\n    Examples:\n      | itemId |\n      | 1 |\n";
        String script = SkeletonMerger.merge(guessed, table, spec).content;
        assertFalse(script.contains("delete guessed"), "不能刪固定的 id：" + script);
        assertTrue(script.indexOf("method post") < script.indexOf("method delete"), script);
        assertTrue(script.contains("* def fixtureId = response['itemId'] || response.id"), script);
        assertTrue(script.contains("Given path '/items/' + fixtureId"), script);
        assertTrue(script.contains("| {\"name\":\"fixture1\"} |"), script);

        Map<String, Object> metrics = RunMetrics.analyzeScript(script, spec);
        assertFalse(((List<?>) metrics.get("missingEndpoints")).contains("DELETE /items/{itemId}"), metrics.toString());
        assertEquals(1, metrics.get("paramsWithValidValue"), metrics.toString());
    }
}
