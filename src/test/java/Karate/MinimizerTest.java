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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** 方法 F：依實測結果合併、合併後再驗證、失敗就對半拆、依 ODG 排序。 */
class MinimizerTest {

    private static final String SWAGGER = """
            {"openapi":"3.0.0","servers":[{"url":"http://placeholder"}],"paths":{
              "/things":{
                "get":{"parameters":[{"name":"page","in":"query","schema":{"type":"integer","minimum":1,"maximum":10}},
                                     {"name":"size","in":"query","schema":{"type":"integer","minimum":1,"maximum":50}}],
                  "responses":{"200":{"description":"ok"},"400":{"description":"bad"}}},
                "post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object","required":["name","size"],
                  "properties":{"name":{"type":"string","minLength":1,"maxLength":20},"size":{"type":"integer","minimum":0,"maximum":9},
                                "color":{"type":"string","enum":["red","blue"]}}}}}},
                  "responses":{"201":{"description":"ok"},"400":{"description":"bad"}}}},
              "/things/{id}":{"parameters":[{"name":"id","in":"path","required":true,"schema":{"type":"integer","minimum":1}}],
                "delete":{"responses":{"204":{"description":"ok"},"400":{"description":"bad"},"404":{"description":"no"}}}}}}
            """;

    private static final Map<String, Map<String, String>> BASES = Map.of(
            "POST /things", Map.of("name", "abc", "size", "5", "color", "red"),
            "GET /things", Map.of("page", "1", "size", "20"));

    private HttpServer server;
    private String base;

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

    private static String field(String body, String name) {
        Matcher m = Pattern.compile("\"" + name + "\"\\s*:\\s*(\"([^\"]*)\"|-?\\d+)").matcher(body);
        return m.find() ? (m.group(2) != null ? m.group(2) : m.group(1)) : null;
    }

    private static boolean intIn(String v, int min, int max) {
        try {
            int n = Integer.parseInt(v);
            return n >= min && n <= max;
        } catch (Exception e) {
            return false;
        }
    }

    private void handle(HttpExchange x) throws IOException {
        String method = x.getRequestMethod();
        String path = x.getRequestURI().getPath();
        String query = x.getRequestURI().getQuery() == null ? "" : x.getRequestURI().getQuery();
        String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        int status;
        if (path.equals("/things") && method.equals("GET")) {
            String page = query.replaceAll(".*page=([^&]*).*", "$1"), size = query.replaceAll(".*size=([^&]*).*", "$1");
            status = (!query.contains("page=") || intIn(page, 1, 10)) && (!query.contains("size=") || intIn(size, 1, 50)) ? 200 : 400;
        } else if (path.equals("/things") && method.equals("POST")) {
            String name = field(body, "name"), size = field(body, "size"), color = field(body, "color");
            boolean ok = name != null && !name.isEmpty() && name.length() <= 20 && intIn(size, 0, 9)
                    && (color == null || color.equals("red") || color.equals("blue"));
            // 只有兩個值放在一起才出錯：單獨送都正常
            status = ok && "boom".equals(name) && "9".equals(size) ? 500 : ok ? 201 : 400;
        } else if (method.equals("DELETE")) {
            status = path.matches("/things/\\d+") && !path.equals("/things/0") ? 404 : 400;
        } else {
            status = 405;
        }
        x.sendResponseHeaders(status, -1);
        x.close();
    }

    private String script() {
        return "Feature: t\n\n  Background:\n    * url '" + base + "'\n\n"
                + "  #001\n  Scenario Outline: delete invalid\n    Given path '/things/<id>'\n    When method delete\n"
                + "    Then " + StatusSets.NEG_4XX_MATCH + "\n    Examples:\n      | id |\n      | 0 |\n      | abc |\n\n"
                + "  #002\n  Scenario Outline: list valid\n    Given path '/things'\n    And param page = '<page>'\n    And param size = '<size>'\n"
                + "    When method get\n    Then " + StatusSets.POSITIVE_MATCH + "\n    Examples:\n      | page | size |\n"
                + "      | 1 | 20 |\n      | 10 | 20 |\n      | 1 | 1 |\n      | 1 | 50 |\n\n"
                + "  #003\n  Scenario Outline: create valid\n    Given path '/things'\n"
                + "    And request { \"name\": \"<name>\", \"size\": <size>, \"color\": \"<color>\" }\n    When method post\n"
                + "    Then " + StatusSets.POSITIVE_MATCH + "\n    Examples:\n      | name | size | color |\n"
                + "      | abc | 5 | red |\n      | boom | 5 | red |\n      | abc | 9 | red |\n      | abc | 5 | blue |\n"
                + "      | a | 5 | red |\n      | aaaaaaaaaaaaaaaaaaaa | 5 | red |\n      | abc | 0 | red |\n\n"
                + "  #004\n  Scenario Outline: create invalid\n    Given path '/things'\n"
                + "    And request { \"name\": \"<name>\", \"size\": <size>, \"color\": \"<color>\" }\n    When method post\n"
                + "    Then " + StatusSets.NEG_4XX_MATCH + "\n    Examples:\n      | name | size | color |\n"
                + "      |  | 5 | red |\n      | aaaaaaaaaaaaaaaaaaaaa | 5 | red |\n      | abc | -1 | red |\n      | abc | 10 | red |\n"
                + "      | abc | 5 | green |\n      | xyz | 5 | red |\n";
    }

    private KarateExecutor executor() {
        return new KarateExecutor(KarateExecutor.ExecutorConfig.realRun().executeTimeoutSeconds(60).connectTimeoutMs(2000).readTimeoutMs(3000));
    }

    private static List<String> rows(String script, String outline) {
        String block = script.substring(script.indexOf("Scenario Outline: " + outline));
        block = block.substring(block.indexOf("Examples:"));
        int next = block.indexOf("Scenario");
        if (next > 0) block = block.substring(0, next);
        return block.lines().map(String::trim).filter(l -> l.startsWith("|")).skip(1).toList();
    }

    @Test
    void mergesExpectedRowsKeepsUnexpectedAndSplitsCombinationFailures() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER.replace("http://placeholder", base));
        KarateExecutor ex = executor();
        String before = script();
        Minimizer.Result r = Minimizer.minimize(before, spec, BASES, OperationGraph.EMPTY,
                s -> ex.executeTest(s, "min", KarateExecutor.TestMode.EXECUTE).getScenarioRecords(), "run_test");
        String after = r.content();

        assertTrue(r.rowsAfter() < r.rowsBefore(), r.rowsBefore() + " -> " + r.rowsAfter() + "\n" + after);

        // 合併後每個原本的值都還在
        List<String> created = rows(after, "create valid");
        for (String v : List.of("boom", "a |", "aaaaaaaaaaaaaaaaaaaa |", "| 9 |", "| 0 |", "blue"))
            assertTrue(created.stream().anyMatch(l -> l.contains(v)), v + " 不見了：" + created);
        // boom 和 9 放在一起會 500，要被拆開
        assertTrue(created.stream().noneMatch(l -> l.contains("boom") && l.contains("| 9 |")), created.toString());
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("合在一起才出錯")), r.notes().toString());

        // 負向列：一般欄位錯誤合併；預期被拒絕卻成功的 xyz 保留原樣
        List<String> invalid = rows(after, "create invalid");
        assertTrue(invalid.size() < 6, invalid.toString());
        assertTrue(invalid.contains("| xyz | 5 | red |"), invalid.toString());
        for (String v : List.of("| -1 |", "| 10 |", "green", "aaaaaaaaaaaaaaaaaaaaa |"))
            assertTrue(invalid.stream().anyMatch(l -> l.contains(v)), v + " 不見了：" + invalid);

        // 路徑參數只有一欄，合併不會變少
        assertEquals(List.of("| 0 |", "| abc |"), rows(after, "delete invalid"));

        assertTrue(after.contains("# 精簡："), after);
        assertFalse(r.mapping().isEmpty());

        // 精簡後的腳本除了原本就不符預期的 xyz，全部通過
        KarateExecutor.ExecutionResult run = ex.executeTest(after, "after", KarateExecutor.TestMode.EXECUTE);
        assertEquals(1, run.getScenariosFailed(), KarateLogDigest.from(run).toPromptText(3000) + "\n" + after);

        // 覆蓋率不能變
        Map<String, Object> m0 = RunMetrics.analyzeScript(before, spec), m1 = RunMetrics.analyzeScript(after, spec);
        for (String k : List.of("paramsWithValidValue", "paramsWithInvalidValue", "boundaryValuesCovered"))
            assertEquals(m0.get(k), m1.get(k), k);
    }

    @Test
    void scenarioWithoutAnHttpCallDoesNotStopMinimization() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER.replace("http://placeholder", base));
        KarateExecutor ex = executor();
        String script = script() + "\n  Scenario: no call\n    * def x = 1\n    * match x == 1\n";
        Minimizer.Result r = Minimizer.minimize(script, spec, BASES, OperationGraph.EMPTY,
                s -> ex.executeTest(s, "min", KarateExecutor.TestMode.EXECUTE).getScenarioRecords(), "run_test");
        assertTrue(r.rowsAfter() < r.rowsBefore(), r.rowsBefore() + " -> " + r.rowsAfter());
        assertTrue(r.content().contains("Scenario: no call"), r.content());
    }

    @Test
    void quickCheckMergesOnlyPositiveRowsAndDropsPlainNegatives() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER.replace("http://placeholder", base));
        KarateExecutor ex = executor();
        // 負向的 Outline 標了 API_SUSPECT 的要留著（已經找到的問題），其他負向的拿掉
        String flagged = script().replace("  #004\n  Scenario Outline: create invalid", "  #004\n  # API_SUSPECT: xyz\n  Scenario Outline: create invalid");
        Minimizer.Result r = Minimizer.quickCheck(flagged, spec, BASES, OperationGraph.EMPTY,
                s -> ex.executeTest(s, "quick", KarateExecutor.TestMode.EXECUTE).getScenarioRecords(), "run_test");
        String out = r.content();
        assertFalse(out.contains("delete invalid"), "沒有找到問題的負向 Outline 不放：" + out);
        assertTrue(out.contains("create invalid"), out);
        assertEquals(6, rows(out, "create invalid").size(), "負向列不合併：" + out);
        assertTrue(rows(out, "create valid").size() < 7, out);
    }

    @Test
    void tagLinesStayWithTheirScenarioWhenReordered() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER.replace("http://placeholder", base));
        OperationGraph graph = OperationGraph.parse("digraph G {\n  1 [ label=\"GET /things\" ];\n  2 [ label=\"POST /things\" ];\n  1 -> 2 [ label=\"name\" ];\n}\n");
        String tagged = script().replace("  Scenario Outline: list valid", "  @important @regression\n  Scenario Outline: list valid");
        String ordered = Minimizer.orderByGraph(tagged, spec, graph);
        assertTrue(ordered.contains("@important @regression\n  Scenario Outline: list valid"), ordered);
    }

    @Test
    void endpointsWithoutABaseRowAreNotMerged() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER.replace("http://placeholder", base));
        KarateExecutor ex = executor();
        Minimizer.Result r = Minimizer.minimize(script(), spec, Map.of(), OperationGraph.EMPTY,
                s -> ex.executeTest(s, "min", KarateExecutor.TestMode.EXECUTE).getScenarioRecords(), "run_test");
        assertEquals(r.rowsBefore(), r.rowsAfter());
        assertEquals(1, r.verifyRuns(), "沒有合併就不用再驗證");
    }

    @Test
    void scenariosFollowTheGraphAndDeletesRunLast() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER.replace("http://placeholder", base));
        OperationGraph graph = OperationGraph.parse("digraph G {\n  1 [ label=\"GET /things\" ];\n  2 [ label=\"POST /things\" ];\n"
                + "  3 [ label=\"DELETE /things/{id}\" ];\n  1 -> 2 [ label=\"name\" ];\n  3 -> 2 [ label=\"id\" ];\n}\n");
        String ordered = Minimizer.orderByGraph(script(), spec, graph);
        int post = ordered.indexOf("create valid"), get = ordered.indexOf("list valid"), delete = ordered.indexOf("delete invalid");
        assertTrue(post < get && get < delete, ordered);
        assertTrue(ordered.indexOf("#001") < ordered.indexOf("create valid"), "編號要重新排：" + ordered);
        assertTrue(ordered.indexOf("Background:") < post);
    }
}
