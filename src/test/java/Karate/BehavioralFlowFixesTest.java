package Karate;

import FileChooser.MultiFileChooser.FileData;
import Karate.tools.*;
import Start.Common.ModeRunner;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Behavioral 的 prompt 要求多步驟流程，合併和修復都不能破壞這種 Outline。 */
class BehavioralFlowFixesTest {

    private static final String SWAGGER = """
            {"openapi":"3.0.0","paths":{
              "/login":{"post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object","required":["user","password"],
                 "properties":{"user":{"type":"string"},"password":{"type":"string"}}}}}},"responses":{"200":{"description":"ok"}}}},
              "/things":{"post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object","required":["name"],
                 "properties":{"name":{"type":"string","minLength":1,"maxLength":20},"labels":{"type":"array","items":{"type":"string"}}}}}}},
                 "responses":{"201":{"description":"ok"},"400":{"description":"bad"}}}}}}
            """;
    private static final String OK = "    Then match [200, 201, 202, 204] contains responseStatus\n";
    private static final String HEAD = "Feature: flow\n\n  Background:\n    * url 'http://x'\n\n";
    /** LLM 把陣列寫成字串，登入的帳號密碼寫死 */
    private static final String LOGIN_THEN_CREATE = HEAD + "  Scenario Outline: login then create\n    Given path '/login'\n"
            + "    And request { \"user\": \"demo\", \"password\": \"pw\" }\n    When method post\n" + OK
            + "    * def token = response.token\n    Given path '/things'\n    And header Authorization = 'Bearer ' + token\n"
            + "    And request { name: '<name>', labels: <labels> }\n    When method post\n" + OK
            + "    Examples:\n      | name | labels |\n      | a | b |\n";

    private static TestRow row(String ep, String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return new TestRow(ep, TestRow.POSITIVE, m, "", "program", false);
    }

    private static ParamTable table() {
        ParamTable t = new ParamTable();
        t.add(row("POST /login", "user", "u1", "password", "p1"));
        t.add(row("POST /things", "name", "n1", "labels", "x"));
        t.add(row("POST /things", "name", "n2", "labels", "y"));
        return t;
    }

    @Test
    void onlyTheRequestWithPlaceholdersIsFilledAndRewritten() {
        String script = SkeletonMerger.merge(LOGIN_THEN_CREATE, table(), SwaggerSpec.parse(SWAGGER)).content;
        String flow = script.substring(script.indexOf("login then create"));
        flow = flow.substring(0, flow.indexOf("Scenario", 20) < 0 ? flow.length() : flow.indexOf("Scenario", 20));

        assertTrue(flow.contains("\"user\": \"demo\", \"password\": \"pw\""), "準備動作不能動：" + flow);
        assertFalse(flow.contains("<user>"), "Examples 沒有這一欄，會送出字面文字：" + flow);
        assertTrue(flow.contains("\"labels\": [\"<labels>\"]"), "要填的請求一樣照 Swagger 重寫：" + flow);
        assertTrue(flow.contains("| n1 | x |") && flow.contains("| n2 | y |"), flow);
        assertTrue(flow.contains("And header Authorization = 'Bearer ' + token"), flow);
    }

    @Test
    void aFlowIsNotUsedAsATemplateForOtherClasses() {
        ParamTable t = table();
        t.add(new TestRow("POST /things", TestRow.NEG_4XX, Map.of("name", "", "labels", "x"), "name: 太短", "program", false));
        String script = SkeletonMerger.merge(LOGIN_THEN_CREATE, t, SwaggerSpec.parse(SWAGGER)).content;
        int negative = script.indexOf("[400");
        assertTrue(negative > 0, script);
        String block = script.substring(script.lastIndexOf("Scenario", negative), negative);
        assertFalse(block.contains("/login"), "負向 Outline 不能帶著登入步驟：" + block);
    }

    @Test
    void repairDoesNotChangeAssertionsOfAFlow() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/login", x -> { x.sendResponseHeaders(200, -1); x.close(); });
        server.createContext("/things", x -> { x.sendResponseHeaders(400, -1); x.close(); });
        server.start();
        try {
            String script = "Feature: t\n\n  Background:\n    * url 'http://127.0.0.1:" + server.getAddress().getPort() + "'\n\n"
                    + "  Scenario Outline: flow\n    Given path '/login'\n    And request {}\n    When method post\n" + OK
                    + "    Given path '/things'\n    And request { \"name\": \"<name>\" }\n    When method post\n" + OK
                    + "    Examples:\n      | name |\n      | a |\n";
            KarateExecutor.ExecutionResult run = new KarateExecutor(KarateExecutor.ExecutorConfig.realRun()
                    .executeTimeoutSeconds(30).connectTimeoutMs(2000).readTimeoutMs(3000))
                    .executeTest(script, "flow", KarateExecutor.TestMode.EXECUTE);
            ScriptStatusRepair.Result r = ScriptStatusRepair.repair(script, run.getScenarioRecords());
            assertFalse(r.changed(), r.content);
            assertTrue(r.unresolved.stream().anyMatch(u -> u.contains("不改斷言")), r.unresolved.toString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void bLineTimeoutIsNeverShorterThanItsStages() {
        assertEquals(1500, KarateGeneratorGPT.bLineTimeoutSeconds(15, false), "小 API 維持原本的上限");
        assertEquals(1800 + 900 + 180, KarateGeneratorGPT.bLineTimeoutSeconds(100, false));
        assertEquals(1800 + 900 + 180 + 300, KarateGeneratorGPT.bLineTimeoutSeconds(100, true), "問答的時間也要算");
    }

    @Test
    void bothModesUseTheSameDefaultVerificationLevel() throws Exception {
        KarateGeneratorGPT generator = Mockito.mock(KarateGeneratorGPT.class);
        ModeRunner runner = new ModeRunner();
        ReflectionTestUtils.setField(runner, "karateGeneratorGPT", generator);
        List<FileData> files = List.of(new FileData("swagger.json", SWAGGER));

        runner.run("behavioral", files);
        Mockito.verify(generator).execute(Mockito.eq("behavioral"), Mockito.anyList());
        Mockito.verify(generator, Mockito.never()).execute(Mockito.eq("behavioral"), Mockito.anyList(), Mockito.any());

        runner.run("behavioral", files, "custom");
        Mockito.verify(generator).execute(Mockito.eq("behavioral"), Mockito.anyList(), Mockito.eq("custom"));
    }

    @Test
    void authAndCleanupAreAppliedEvenWithoutAnyParamRows() throws Exception {
        String swagger = """
                {"openapi":"3.0.0","servers":[{"url":"http://127.0.0.1:%d"}],"security":[{"api_key":[]}],
                 "components":{"securitySchemes":{"api_key":{"type":"apiKey","in":"header","name":"X-API-KEY"}}},
                 "paths":{"/health":{"get":{"responses":{"200":{"description":"ok"}}}}}}
                """;
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/health", x -> { x.sendResponseHeaders(200, -1); x.close(); });
        server.start();
        String full = swagger.formatted(server.getAddress().getPort());
        String skeleton = "```karate\nFeature: t\n\n  Background:\n    * url 'http://127.0.0.1:" + server.getAddress().getPort() + "'\n\n"
                + "  Scenario: health\n    Given path '/health'\n    When method get\n" + OK + "```\n";
        ChatModel llm = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                return new ChatResponse(List.of(new Generation(new AssistantMessage(skeleton))));
            }
        };

        List<Path> dirs = List.of(Paths.get("output", "karate"), Paths.get("output", "karate-logs"), Paths.get("output", "metrics"));
        Set<Path> before = files(dirs);
        KarateGeneratorGPT gen = new KarateGeneratorGPT();
        gen.chatModel = llm;
        System.setProperty(ApiAuth.PROPERTY_NAME, "test-key");
        try {
            gen.execute("structural", List.of(new FileData("swagger.json", full)), null);
            Set<Path> created = files(dirs);
            created.removeAll(before);
            Path feature = created.stream().filter(p -> p.toString().endsWith(".feature")).findFirst().orElseThrow();
            String script = Files.readString(feature);
            assertTrue(script.contains("latgaApiKey"), "參數表是空的也要有認證：" + script);
            assertFalse(script.contains("test-key"), "key 不能寫進腳本");
        } finally {
            System.clearProperty(ApiAuth.PROPERTY_NAME);
            server.stop(0);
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
}
