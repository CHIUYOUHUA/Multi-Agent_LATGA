package Karate;

import Karate.tools.*;
import com.intuit.karate.Results;
import com.intuit.karate.Runner;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 案例分成重要、中等、次要：每個等級一個加標籤的 Examples 區塊，--tags @regression 只跑重要的。 */
class CaseLevelsTest {

    private static final String SWAGGER = """
            {"openapi":"3.0.0","servers":[{"url":"http://placeholder"}],"paths":{
              "/things":{"get":{"parameters":[
                  {"name":"page","in":"query","required":true,"schema":{"type":"integer","minimum":1,"maximum":10}},
                  {"name":"tag","in":"query","schema":{"type":"string","enum":["a","b","c"]}}],
                "responses":{"200":{"description":"ok"},"400":{"description":"bad"}}}},
              "/others":{"get":{"parameters":[{"name":"q","in":"query","schema":{"type":"integer","minimum":1}}],
                "responses":{"200":{"description":"ok"}}}}}}
            """;

    private static String script(String base) {
        return "Feature: t\n\n  Background:\n    * url '" + base + "'\n\n"
                + "  Scenario Outline: GET /things - POSITIVE\n    Given path '/things'\n    And param page = '<page>'\n    And param tag = '<tag>'\n"
                + "    When method get\n    Then " + StatusSets.POSITIVE_MATCH + "\n    Examples:\n      | page | tag |\n"
                + "      | 5 | a |\n      | 1 | a |\n      | 5 | b |\n      | 10 | a |\n\n"
                + "  Scenario Outline: GET /others - POSITIVE\n    Given path '/others'\n    And param q = '<q>'\n"
                + "    When method get\n    Then " + StatusSets.POSITIVE_MATCH + "\n    Examples:\n      | q |\n      | 3 |\n";
    }

    @Test
    void rowsAreSplitIntoTaggedExamplesByLevel() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER);
        String typicalPage = ParamCandidateFinder.typical(spec.endpoint("GET /things").param("page"));
        assertEquals("5", typicalPage, "測試假設 page 的正常值是 5");
        Map<String, Map<String, String>> bases = Map.of("GET /things", Map.of("page", "5", "tag", "a"));
        CaseLevels.Result r = CaseLevels.apply(script("http://x"), spec, new ParamTable(), bases, List.of());
        String out = r.content();

        int important = out.indexOf("@important @regression"), medium = out.indexOf("@medium"), minor = out.indexOf("@minor");
        assertTrue(important > 0 && medium > important && minor > medium, out);
        String importantBlock = out.substring(important, medium);
        assertTrue(importantBlock.contains("| 5 | a |"), "基準列是重要：" + out);
        String mediumBlock = out.substring(medium, out.indexOf("@minor", medium));
        assertTrue(mediumBlock.contains("| 1 | a |") && mediumBlock.contains("| 10 | a |"), "邊界值是中等：" + out);
        assertTrue(out.substring(minor).contains("| 5 | b |"), "其他合法類別是次要：" + out);
        // 基準列沒確認的端點
        assertTrue(out.contains("@minor @unconfirmed"), out);
        assertEquals(1, r.counts().get(CaseLevels.Level.IMPORTANT));
        assertEquals(2, r.counts().get(CaseLevels.Level.MEDIUM));

        // 再跑一次不會重複分
        assertEquals(out, CaseLevels.apply(out, spec, new ParamTable(), bases, List.of()).content());
    }

    @Test
    void karateRunsOnlyTheRegressionRowsWithTheTag() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            x.sendResponseHeaders(200, -1);
            x.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            SwaggerSpec spec = SwaggerSpec.parse(SWAGGER);
            Map<String, Map<String, String>> bases = Map.of("GET /things", Map.of("page", "5", "tag", "a"));
            String graded = CaseLevels.apply(script(base), spec, new ParamTable(), bases, List.of()).content();
            graded = KarateGeneratorGPT.withDependencyNotes(graded, List.of(Map.of("endpoint", "GET /things", "rule", "a <= b", "source", "NAMING", "status", "已確認")));
            assertTrue(graded.startsWith("Feature: t\n  # 參數依賴：\n  #   GET /things  a <= b（NAMING，已確認）"), graded);
            Path dir = Files.createTempDirectory("levels");
            Path feature = dir.resolve("levels.feature");
            Files.writeString(feature, graded, StandardCharsets.UTF_8);

            Results all = Runner.path(feature.toString()).outputCucumberJson(false).outputHtmlReport(false).parallel(1);
            assertEquals(5, all.getScenariosTotal(), graded);
            assertEquals(0, all.getFailCount(), all.getErrorMessages());

            Results regression = Runner.path(feature.toString()).tags("@regression").outputCucumberJson(false).outputHtmlReport(false).parallel(1);
            assertEquals(1, regression.getScenariosTotal(), "只有重要的基準列：" + graded);

            Results noUnconfirmed = Runner.path(feature.toString()).tags("~@unconfirmed").outputCucumberJson(false).outputHtmlReport(false).parallel(1);
            assertEquals(4, noUnconfirmed.getScenariosTotal(), graded);
        } finally {
            server.stop(0);
        }
    }
}
