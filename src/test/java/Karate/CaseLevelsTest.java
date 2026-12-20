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
import java.util.Set;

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

    /** MBCC：第一組基準列是回歸集；第二組基準列放中等最前面；每一列和自己的那組基準比。 */
    @Test
    void mbccRowsAreComparedWithTheirOwnBase() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER);
        Map<String, List<Map<String, String>>> bases = Map.of("GET /things",
                List.of(Map.of("page", "5", "tag", "a"), Map.of("page", "3", "tag", "b")));
        String script = "Feature: t\n\n  Background:\n    * url 'http://x'\n\n"
                + "  Scenario Outline: GET /things - POSITIVE\n    Given path '/things'\n    And param page = '<page>'\n    And param tag = '<tag>'\n"
                + "    When method get\n    Then " + StatusSets.POSITIVE_MATCH + "\n    Examples:\n      | page | tag |\n"
                + "      | 5 | a |\n      | 1 | b |\n      | 3 | b |\n      | 1 | a |\n      | 5 | c |\n      | 3 | c |\n";
        CaseLevels.Result r = CaseLevels.apply(script, spec, new ParamTable(), bases, Set.of(), List.of());
        String out = r.content();
        int important = out.indexOf("@important @regression"), medium = out.indexOf("@medium"), minor = out.indexOf("@minor");
        assertTrue(important > 0 && medium > important && minor > medium, out);
        String importantBlock = out.substring(important, medium);
        assertTrue(importantBlock.contains("| 5 | a |") && !importantBlock.contains("| 3 | b |"), "只有第一組基準列進回歸集：" + out);
        String mediumBlock = out.substring(medium, minor);
        int base2 = mediumBlock.indexOf("| 3 | b |"), bva1 = mediumBlock.indexOf("| 1 | a |"), bva2 = mediumBlock.indexOf("| 1 | b |");
        assertTrue(base2 > 0 && bva1 > base2 && bva2 > bva1, "中等：第二組基準列、第一組的邊界值、第二組的邊界值：" + out);
        String minorBlock = out.substring(minor);
        assertTrue(minorBlock.contains("| 5 | c |") && minorBlock.contains("| 3 | c |"), "其他合法值是次要：" + out);
        assertEquals(1, r.counts().get(CaseLevels.Level.IMPORTANT));
        assertEquals(3, r.counts().get(CaseLevels.Level.MEDIUM));
        assertEquals(2, r.counts().get(CaseLevels.Level.MINOR));
    }

    /** 第二組基準重測到第一組已經找到的同一個問題：中等 @known-issue；狀態碼不一樣是新的問題，留在重要。 */
    @Test
    void repeatedFindingsFromTheSecondBaseLeaveTheRegressionSet() throws Exception {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER);
        Map<String, List<Map<String, String>>> bases = Map.of("GET /things",
                List.of(Map.of("page", "5", "tag", "a"), Map.of("page", "3", "tag", "b")));
        String name = "GET /things - NEG_4XX";
        String script = "Feature: t\n\n  Background:\n    * url 'http://x'\n\n"
                + "  Scenario Outline: " + name + "\n    Given path '/things'\n    And param page = '<page>'\n    And param tag = '<tag>'\n"
                + "    When method get\n    Then " + StatusSets.NEG_4XX_MATCH + "\n    Examples:\n      | page | tag |\n"
                + "      | 5 | zz |\n      | 3 | zz |\n      | 11 | a |\n      | 11 | b |\n";
        List<KarateExecutor.ScenarioRecord> records = List.of(record(name, 0, 200), record(name, 1, 200),
                record(name, 2, 500), record(name, 3, 400));
        CaseLevels.Result r = CaseLevels.apply(script, spec, new ParamTable(), bases, Set.of(), records);
        String out = r.content();
        int known = out.indexOf("@important @regression @known-issue"), repeat = out.indexOf("@medium @known-issue");
        assertTrue(known > 0 && repeat > known, out);
        assertTrue(out.substring(known, repeat).contains("| 5 | zz |") && out.substring(known, repeat).contains("| 11 | a |"), out);
        assertTrue(out.substring(repeat).contains("| 3 | zz |"), "同一個問題、同樣的狀態碼：移出回歸集：" + out);
        assertEquals(1, r.counts().get(CaseLevels.Level.KNOWN_ISSUE_REPEAT));
        // 11|b 回 400 是 API 擋下來了，不是問題，照一般規則分
        assertEquals(2, r.counts().get(CaseLevels.Level.KNOWN_ISSUE));
    }

    /** 基準列的成功回應是快取給的端點，當成基準列未確認。 */
    @Test
    void cachedBasesCountAsUnconfirmed() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER);
        Map<String, List<Map<String, String>>> bases = Map.of("GET /things", List.of(Map.of("page", "5", "tag", "a")),
                "GET /others", List.of(Map.of("q", "3")));
        CaseLevels.Result r = CaseLevels.apply(script("http://x"), spec, new ParamTable(), bases, Set.of("GET /things"), List.of());
        assertEquals(4, r.counts().get(CaseLevels.Level.UNCONFIRMED), r.content());
        assertEquals(1, r.counts().get(CaseLevels.Level.IMPORTANT), r.content());
    }

    private static KarateExecutor.ScenarioRecord record(String name, int index, int status) throws Exception {
        KarateExecutor.ScenarioRecord rec = new KarateExecutor.ScenarioRecord();
        for (String[] f : new String[][]{{"name", null}, {"outlineExample", null}, {"exampleIndex", null}}) {
            java.lang.reflect.Field field = KarateExecutor.ScenarioRecord.class.getDeclaredField(f[0]);
            field.setAccessible(true);
            field.set(rec, switch (f[0]) { case "name" -> name; case "outlineExample" -> true; default -> index; });
        }
        java.lang.reflect.Constructor<KarateExecutor.HttpCallRecord> c = KarateExecutor.HttpCallRecord.class.getDeclaredConstructor(
                String.class, String.class, String.class, int.class, long.class, boolean.class, long.class, String.class);
        c.setAccessible(true);
        java.lang.reflect.Field calls = KarateExecutor.ScenarioRecord.class.getDeclaredField("calls");
        calls.setAccessible(true);
        @SuppressWarnings("unchecked") List<KarateExecutor.HttpCallRecord> list = (List<KarateExecutor.HttpCallRecord>) calls.get(rec);
        list.add(c.newInstance("GET", "http://x/things", null, status, 1L, false, 0L, ""));
        return rec;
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
