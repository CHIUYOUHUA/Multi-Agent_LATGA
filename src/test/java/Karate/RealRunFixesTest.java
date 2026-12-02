package Karate;

import Karate.tools.*;
import Karate.tools.ParamCandidateFinder.Candidate;
import Karate.tools.ParamCandidateFinder.Kind;
import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/** 用有認證、有大量 enum 的真實 API 跑過後找到的問題。 */
class RealRunFixesTest {

    private static final String SECURED = """
            {"openapi":"3.0.0","servers":[{"url":"http://placeholder"}],"security":[{"api_key":[]}],
             "components":{"securitySchemes":{"api_key":{"type":"apiKey","in":"header","name":"X-API-KEY"}}},
             "paths":{"/things":{"get":{"parameters":[{"name":"page","in":"query","schema":{"type":"integer","minimum":1,"maximum":10}}],
               "responses":{"200":{"description":"ok"},"401":{"description":"no"}}}}}}
            """;

    private static Map<String, Kind> kinds(ParamConstraint p) {
        return ParamCandidateFinder.find(p).stream().collect(Collectors.toMap(Candidate::value, Candidate::kind));
    }

    // ── 認證 ──

    @Test
    void readsAuthSchemes() {
        assertEquals(List.of(new ApiAuth.Scheme("header", "X-API-KEY", "")), SwaggerSpec.parse(SECURED).authSchemes());
        assertEquals(List.of(), SwaggerSpec.parse("{\"openapi\":\"3.0.0\",\"paths\":{}}").authSchemes());

        String bearer = SECURED.replace("{\"type\":\"apiKey\",\"in\":\"header\",\"name\":\"X-API-KEY\"}", "{\"type\":\"http\",\"scheme\":\"bearer\"}");
        assertEquals(List.of(new ApiAuth.Scheme("header", "Authorization", "Bearer ")), SwaggerSpec.parse(bearer).authSchemes());
    }

    @Test
    void scriptNeverContainsTheKeyAndFakeKeysAreRemoved() {
        String script = "Feature: t\n\n  Background:\n    * url 'http://x'\n    * header X-API-KEY = 'test-api-key-123456'\n\n"
                + "  Scenario: a\n    Given path '/things'\n    And header x-api-key = 'other'\n    When method get\n    Then status 200\n";
        String out = ApiAuth.applyToScript(script, SwaggerSpec.parse(SECURED));
        assertFalse(out.contains("test-api-key-123456"), out);
        assertFalse(out.contains("other"), out);
        assertTrue(out.contains("configure headers = { 'X-API-KEY': '#(latgaApiKey)' }"), out);
        assertTrue(out.indexOf("* url") < out.indexOf("latgaApiKey"), out);
        assertEquals(out, ApiAuth.applyToScript(out, SwaggerSpec.parse(SECURED)), "重複套用結果一樣");

        String noAuth = "{\"openapi\":\"3.0.0\",\"paths\":{}}";
        assertEquals(script, ApiAuth.applyToScript(script, SwaggerSpec.parse(noAuth)));
    }

    @Test
    void keyReachesTheApiFromScriptAndVerifier() throws Exception {
        List<String> seen = Collections.synchronizedList(new ArrayList<>());
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/things", x -> {
            String key = x.getRequestHeaders().getFirst("X-API-KEY");
            seen.add(String.valueOf(key));
            x.sendResponseHeaders("secret-key".equals(key) ? 200 : 401, -1);
            x.close();
        });
        server.start();
        System.setProperty(ApiAuth.PROPERTY_NAME, "secret-key");
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            SwaggerSpec spec = SwaggerSpec.parse(SECURED.replace("http://placeholder", base));
            assertFalse(ApiAuth.blocked(spec));

            String script = "Feature: t\n\n  Background:\n    * url '" + base + "'\n\n  Scenario: a\n    Given path '/things'\n"
                    + "    When method get\n    Then match [200, 201, 202, 204] contains responseStatus\n";
            String authed = ApiAuth.applyToScript(script, spec);
            assertFalse(authed.contains("secret-key"), "key 不能寫進腳本");

            // 存檔前的整理不能把認證步驟弄壞
            String fixed = new KarateScriptFixer().fixFormatOnly(authed).getFixedContent();
            KarateExecutor.ExecutionResult run = new KarateExecutor(KarateExecutor.ExecutorConfig.realRun()
                    .executeTimeoutSeconds(30).connectTimeoutMs(2000).readTimeoutMs(3000))
                    .executeTest(fixed, "auth", KarateExecutor.TestMode.EXECUTE);
            assertEquals(0, run.getScenariosFailed(), fixed + "\n" + seen);
            assertEquals("secret-key", seen.get(seen.size() - 1));

            ParamTable table = new ParamTable();
            table.add(new TestRow("GET /things", TestRow.POSITIVE, Map.of("page", "1"), "", "program", false));
            ParamHttpVerifier.Report report = new ParamHttpVerifier(spec, base).verify(table);
            assertTrue(report.confirmed > 0, report.unresolved.toString());
            assertTrue(report.unresolved.stream().noneMatch(u -> u.contains("401")), report.unresolved.toString());
        } finally {
            System.clearProperty(ApiAuth.PROPERTY_NAME);
            server.stop(0);
        }
    }

    @Test
    void withoutAKeyTheScriptStillRunsAndReportsBlocked() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/things", x -> {
            x.sendResponseHeaders(401, -1);
            x.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            SwaggerSpec spec = SwaggerSpec.parse(SECURED.replace("http://placeholder", base));
            if (System.getenv(ApiAuth.ENV_NAME) == null) assertTrue(ApiAuth.blocked(spec));

            String script = ApiAuth.applyToScript("Feature: t\n\n  Background:\n    * url '" + base + "'\n\n  Scenario: a\n    Given path '/things'\n"
                    + "    When method get\n    Then match [400, 401, 403, 404, 405, 406, 409, 410, 413, 414, 415, 422, 429, 431] contains responseStatus\n", spec);
            KarateExecutor.ExecutionResult run = new KarateExecutor(KarateExecutor.ExecutorConfig.realRun()
                    .executeTimeoutSeconds(30).connectTimeoutMs(2000).readTimeoutMs(3000))
                    .executeTest(script, "noauth", KarateExecutor.TestMode.EXECUTE);
            assertEquals(0, run.getScenariosFailed(), "沒有 key 時 null 不能讓腳本出錯：" + script);
        } finally {
            server.stop(0);
        }
    }

    // ── enum ──

    private static ParamConstraint withEnum(String type, List<String> values, Double min, Double max, String format) {
        return new ParamConstraint("p", "query", false, type, values, min, max, null, null, null, format, false, false, null, null);
    }

    @Test
    void enumValuesThatContradictTheirOwnFieldAreDropped() {
        ParamConstraint n = withEnum("integer", List.of("1", "50", "100", "-9", "200", "invalid"), 1.0, 100.0, null);
        assertEquals(List.of("1", "50", "100"), n.enumValues);
        assertEquals(List.of("-9", "200", "invalid"), n.droppedEnumValues);

        // 全部都矛盾：當成沒有 enum，改用 format 的規則
        ParamConstraint d = withEnum("string", List.of("validString", "!!!", "123", " ".repeat(1000)), null, null, "date");
        assertEquals(List.of(), d.enumValues);
        assertEquals("(空白)", d.droppedEnumValues.get(3));
        assertEquals(Kind.INVALID, kinds(d).get("2024-13-01"));
    }

    @Test
    void hugeEnumIsSampledEvenly() {
        List<String> many = IntStream.range(0, 250).mapToObj(i -> "V" + i).collect(Collectors.toList());
        ParamConstraint p = withEnum("string", many, null, null, null);
        List<String> valid = ParamCandidateFinder.find(p).stream()
                .filter(c -> c.kind() == Kind.VALID && many.contains(c.value())).map(Candidate::value).collect(Collectors.toList());
        assertEquals(ParamCandidateFinder.ENUMERATION_VALID_TARGET, valid.size(), valid.toString());
        assertTrue(valid.contains("V0") && valid.contains("V249"), valid.toString());
    }

    @Test
    void numericEnumIsEnumerated() {
        Map<String, Kind> c = kinds(withEnum("integer", List.of("1", "50", "100"), 1.0, 100.0, null));
        assertEquals(Kind.INVALID, c.get("notInEnumValue"));
        for (String v : List.of("1", "50", "100")) assertEquals(Kind.VALID, c.get(v), v);
    }

    // ── 語法偵測 ──

    @Test
    void wordsInScenarioNamesAndExamplesAreNotJava() {
        String script = "Feature: t\n\n  Background:\n    * url 'http://x'\n\n  Scenario Outline: Retrieve a public url and class info\n"
                + "    Given path '/things/<id>'\n    When method get\n    Then match [200, 201, 202, 204] contains responseStatus\n"
                + "    Examples:\n      | id |\n      | public x |\n";
        var result = new KarataSyntaxDetector().detect(script);
        assertTrue(result.problems.stream().noneMatch(p -> p.type.contains("Java")), result.problems.toString());
    }

    // ── log ──

    @Test
    void groupedMessagesCollapseByReason() {
        PrintStream original = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            LogRouter.printGrouped("x：", List.of("A：需要認證（401）", "B：需要認證（401）", "C：沒有資源"));
        } finally {
            System.setOut(original);
        }
        String out = captured.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("需要認證（401）（2 項）"), out);
        assertTrue(out.contains("沒有資源（1 項）"), out);
    }
}
