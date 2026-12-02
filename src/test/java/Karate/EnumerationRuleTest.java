package Karate;

import Karate.tools.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** 沒有邊界的參數用等價劃分和列舉；另外驗證腳本排版（編號緊貼 Scenario、Background 縮排）。 */
class EnumerationRuleTest {

    private static final Set<String> BREEDS = Set.of("akita", "bulldog", "boxer", "husky", "pug", "beagle", "collie");

    @Test
    void parameterWithoutBoundsIsEnumeratedFromTheRealApi() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/breeds", x -> {
            byte[] body = "{\"message\":{\"akita\":[],\"bulldog\":[],\"boxer\":[],\"husky\":[],\"pug\":[],\"beagle\":[],\"collie\":[]},\"status\":\"success\"}"
                    .getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, body.length);
            x.getResponseBody().write(body);
            x.close();
        });
        server.createContext("/breed/", x -> {
            String breed = x.getRequestURI().getPath().split("/")[2];
            x.sendResponseHeaders(BREEDS.contains(breed) ? 200 : 404, -1);
            x.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String swagger = "{\"openapi\":\"3.0.0\",\"servers\":[{\"url\":\"" + base + "\"}],\"paths\":{"
                    + "\"/breeds\":{\"get\":{\"responses\":{\"200\":{\"description\":\"ok\",\"content\":{\"application/json\":{\"schema\":{\"type\":\"object\"}}}}}}},"
                    + "\"/breed/{breed}\":{\"get\":{\"parameters\":[{\"name\":\"breed\",\"in\":\"path\",\"required\":true,\"schema\":{\"type\":\"string\"}}],"
                    + "\"responses\":{\"200\":{\"description\":\"ok\"},\"404\":{\"description\":\"no\"}}}}}}";
            SwaggerSpec spec = SwaggerSpec.parse(swagger);
            ParamTable table = new ParamAgent(null).generate(swagger,
                    new SwaggerConstraintAnalyzer().decideStrategies(swagger), "", "", null);

            ParamHttpVerifier.Report report = new ParamHttpVerifier(spec, base).verify(table);

            List<String> valid = report.table.find("GET /breed/{breed}", TestRow.POSITIVE).stream()
                    .map(r -> r.values().get("breed")).collect(Collectors.toList());
            List<String> invalid = report.table.find("GET /breed/{breed}", TestRow.NEG_4XX).stream()
                    .map(r -> r.values().get("breed")).collect(Collectors.toList());

            assertEquals(5, valid.size(), "列舉 5 個真實存在的值：" + valid);
            assertTrue(BREEDS.containsAll(valid), "status、message 這些 key 不是品種：" + valid);
            assertTrue(invalid.containsAll(List.of("nonexistent-zzz-999", "12345")), invalid.toString());
        } finally {
            server.stop(0);
        }
    }

    private static final String SPEC = "{\"openapi\":\"3.0.0\",\"paths\":{\"/breed/{breed}\":{\"get\":{\"parameters\":[{\"name\":\"breed\",\"in\":\"path\",\"required\":true,"
            + "\"schema\":{\"type\":\"string\"}}],\"responses\":{\"200\":{\"description\":\"ok\"}}}},"
            + "\"/item/{id}\":{\"get\":{\"parameters\":[{\"name\":\"id\",\"in\":\"path\",\"required\":true,"
            + "\"schema\":{\"type\":\"integer\"}}],\"responses\":{\"200\":{\"description\":\"ok\"}}}}}}";

    private static String outline(String match, String... values) {
        StringBuilder sb = new StringBuilder("  Scenario Outline: x\n    Given path '/breed/<breed>'\n    When method get\n    Then "
                + match + "\n    Examples:\n      | breed |\n");
        for (String v : values) sb.append("      | ").append(v).append(" |\n");
        return sb.append("\n").toString();
    }

    @SuppressWarnings("unchecked")
    @Test
    void metricsCountEnumeratedValuesByExpectedResult() {
        SwaggerSpec spec = SwaggerSpec.parse(SPEC);
        String enough = "Feature: t\n\n" + outline(StatusSets.POSITIVE_MATCH, "akita", "pug", "boxer", "husky", "collie")
                + outline(StatusSets.NEG_4XX_MATCH, "nope", "12345");
        Map<String, Object> m = RunMetrics.analyzeScript(enough, spec);
        assertEquals(1, m.get("enumerationParamsTotal"), "id 是整數，有型別邊界，不算列舉參數");
        assertEquals(1, m.get("enumerationParamsReachedTarget"));
        Map<String, Object> row = ((List<Map<String, Object>>) m.get("enumerationParams")).get(0);
        assertEquals(5, row.get("acceptedValues"));
        assertEquals(2, row.get("rejectedValues"));

        String tooFew = "Feature: t\n\n" + outline(StatusSets.POSITIVE_MATCH, "akita", "pug", "boxer", "husky")
                + outline(StatusSets.NEG_4XX_MATCH, "nope", "12345");
        assertEquals(0, RunMetrics.analyzeScript(tooFew, spec).get("enumerationParamsReachedTarget"));

        String noRejected = "Feature: t\n\n" + outline(StatusSets.POSITIVE_MATCH, "akita", "pug", "boxer", "husky", "collie");
        assertEquals(0, RunMetrics.analyzeScript(noRejected, spec).get("enumerationParamsReachedTarget"));
    }

    @Test
    void numberCommentStaysWithItsScenarioAndBackgroundIsIndented() {
        String messy = String.join("\n",
                "Feature: t", "", "Background:", "    * url 'http://x'", "", "  #001", "",
                "  Scenario: a", "    Given path '/a'", "    When method get",
                "    Then match [200, 201, 202, 204] contains responseStatus", "  #002", "",
                "  Scenario Outline: b", "    Given path '/b/<id>'", "    When method get",
                "    Then match [200, 201, 202, 204] contains responseStatus",
                "    Examples:", "      | id |", "      | 1 |", "  #003", "",
                "  Scenario: c", "    Given path '/c'", "    When method get",
                "    Then match [200, 201, 202, 204] contains responseStatus");

        String fixed = new KarateScriptFixer().fixFormatOnly(messy).getFixedContent();

        assertTrue(fixed.contains("  Background:\n    * url 'http://x'\n\n  #001\n  Scenario: a"), fixed);
        assertTrue(fixed.contains("responseStatus\n\n  #002\n  Scenario Outline: b"), fixed);
        assertTrue(fixed.contains("      | 1 |\n\n  #003\n  Scenario: c"), fixed);
    }

    @Test
    void keepsBackgroundCommentsThatAreNotBeforeAScenario() {
        String script = "Feature: t\n\n  Background:\n    # base url\n    * url 'http://x'\n\n  Scenario: a\n    Given path '/a'\n    When method get\n    Then match [200, 201, 202, 204] contains responseStatus\n";
        String fixed = new KarateScriptFixer().fixFormatOnly(script).getFixedContent();
        assertTrue(fixed.contains("# base url"), fixed);
        assertTrue(fixed.indexOf("# base url") < fixed.indexOf("* url"), fixed);
    }
}
