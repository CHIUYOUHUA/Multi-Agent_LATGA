package Karate;

import FileChooser.MultiFileChooser.FileData;
import Karate.agent.ParamRepairStage;
import Karate.tools.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Agent 2、3、4 接上主流程：判斷、修復、驗收都有發生，而且不能改預期、不能蓋掉 API 的問題。 */
class RepairAgentsWiringTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String SWAGGER = """
            {"openapi":"3.0.0","servers":[{"url":"http://placeholder"}],"paths":{"/notes":{"post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object","required":["title"],
              "properties":{"title":{"type":"string","minLength":1,"maxLength":10}}}}}},"responses":{"201":{"description":"ok"},"400":{"description":"bad"}}}}}}
            """;

    /** 依 system message 分辨現在是哪個位置，回對應的假回覆。 */
    private static final class RoleModel extends ParamAgentTest.ScriptedModel {
        final List<String> roles = new java.util.ArrayList<>();

        @Override
        public synchronized ChatResponse doChat(ChatRequest request) {
            String all = request.messages().toString();
            String judge = "{\"category\":\"%s\",\"reason\":\"假的判斷\",\"evidence\":\"Scenario\",\"instruction\":\"換一個值\"}";
            String reply = "完成";
            if (all.contains("錯誤判讀員")) {
                roles.add("judge-param");
                reply = judge.formatted("PARAM_WRONG");
            } else if (all.contains("錯誤原因追蹤員")) {
                roles.add("judge-merged");
                reply = judge.formatted("SPEC");
            } else if (all.contains("參數補值師")) {
                roles.add("repair-param");
                boolean used = request.messages().stream().anyMatch(m -> m instanceof ToolExecutionResultMessage);
                if (!used) return ChatResponse.builder().aiMessage(AiMessage.from(List.of(ToolExecutionRequest.builder().id("r").name("regenParamValues")
                        .arguments("{\"rowIndex\":1,\"paramName\":\"title\",\"proposedValue\":\"fine\"}").build()))).build();
            }
            return ChatResponse.builder().aiMessage(AiMessage.from(reply)).build();
        }
    }

    /** title 含 bad 或等於 a 都回 400，其他回 201。 */
    private static HttpServer server() throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/notes", x -> {
            String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            int status = body.contains("bad") || body.contains("\"title\":\"a\"") ? 400 : 201;
            x.sendResponseHeaders(status, -1);
            x.close();
        });
        s.start();
        return s;
    }

    private static TestRow positive(String title, String source) {
        return new TestRow("POST /notes", TestRow.POSITIVE, Map.of("title", title), "", source, false);
    }

    @Test
    void onlyValuesOutsideTheRuleTableAreRepaired() throws Exception {
        HttpServer s = server();
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort();
            SwaggerSpec spec = SwaggerSpec.parse(SWAGGER);
            ParamTable table = new ParamTable();
            table.add(positive("ok", "program"));
            table.add(positive("bad-value", "llm"));    // 規則表沒有這個值：可能是 Agent 想得不好
            table.add(positive("a", "program"));        // 下邊界：被拒絕是 API 的問題，不能換掉
            ParamHttpVerifier verifier = new ParamHttpVerifier(spec, base);
            verifier.setCombination(Combinations.Mode.BCC);    // 假 Agent 用 rowIndex 指定被拒絕的列，順序要固定
            ParamHttpVerifier.Report report = verifier.verify(table);
            assertEquals(2, report.rejected.size(), report.specMismatches.toString());

            RoleModel model = new RoleModel();
            ParamRepairStage.Result result = new ParamRepairStage(spec, verifier, model).run(report);

            List<String> titles = report.table.find("POST /notes", TestRow.POSITIVE).stream().map(r -> r.values().get("title")).toList();
            assertTrue(titles.contains("fine"), "Agent 3 換掉規則表以外的值：" + titles + " " + result);
            assertFalse(titles.contains("bad-value"), titles.toString());
            assertTrue(titles.contains("a"), "邊界值被拒絕要留著，這是測試找到的問題：" + titles);
            assertEquals(2, result.verdicts().size(), result.toString());
            assertTrue(model.roles.contains("repair-param"), model.roles.toString());
            assertTrue(result.repaired().stream().anyMatch(l -> l.contains("PASS")), "Agent 4 要驗收通過：" + result.repaired());
            assertTrue(result.verdicts().stream().anyMatch(v -> v.contains("API_BUG")), "規則表算的值被拒絕，預設是 API 的問題：" + result.verdicts());
        } finally {
            s.stop(0);
        }
    }

    private JsonNode runFlow(boolean agentsOn, RoleModel agent, HttpServer s) throws Exception {
        String base = "http://127.0.0.1:" + s.getAddress().getPort();
        String pos = StatusSets.POSITIVE_MATCH;
        String skeleton = "```karate\nFeature: notes\n\n  Background:\n    * url '" + base + "'\n\n"
                + "  Scenario Outline: Create note with valid title\n    Given path '/notes'\n    And request { \"title\": \"<title>\" }\n    When method post\n    Then " + pos
                + "\n    Examples:\n      | title |\n      | hello |\n```\n";
        org.springframework.ai.chat.model.ChatModel llm = new org.springframework.ai.chat.model.ChatModel() {
            @Override
            public org.springframework.ai.chat.model.ChatResponse call(Prompt prompt) {
                return new org.springframework.ai.chat.model.ChatResponse(List.of(new Generation(new AssistantMessage(skeleton))));
            }
        };
        List<Path> dirs = List.of(Paths.get("output", "karate"), Paths.get("output", "karate-logs"), Paths.get("output", "metrics"));
        Set<Path> before = files(dirs);
        KarateGeneratorGPT gen = new KarateGeneratorGPT();
        gen.chatModel = llm;
        gen.agentChatModel = agent;
        gen.agentAEnabled = agentsOn;
        gen.agentMergedEnabled = agentsOn;
        gen.agentBEnabled = agentsOn;
        try {
            gen.execute("structural", List.of(new FileData("swagger.json", SWAGGER.replace("http://placeholder", base))), null);
            Set<Path> created = files(dirs);
            created.removeAll(before);
            Path metrics = created.stream().filter(p -> p.getParent().endsWith("metrics") && p.toString().endsWith(".json")).findFirst().orElseThrow();
            Path feature = created.stream().filter(p -> p.toString().endsWith(".feature")).findFirst().orElseThrow();
            assertTrue(Files.readString(feature).contains(pos), "預期不能被改掉");
            return JSON.readTree(metrics.toFile());
        } finally {
            Set<Path> created = files(dirs);
            created.removeAll(before);
            for (Path p : created) Files.deleteIfExists(p);
        }
    }

    @Test
    void mainFlowRunsTheAgentsAndTheSwitchTurnsThemOff() throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/notes", x -> {
            // 全部回 400：正向列一定失敗，才會走到修復
            x.getRequestBody().readAllBytes();
            x.sendResponseHeaders(400, -1);
            x.close();
        });
        s.start();
        try {
            RoleModel on = new RoleModel();
            JsonNode with = runFlow(true, on, s);
            assertTrue(with.path("config").path("agentA").asBoolean() && with.path("config").path("agentMerged").asBoolean(), with.toString());
            assertTrue(on.roles.contains("judge-merged"), "合併後要問 Agent 2：" + on.roles);
            assertTrue(with.path("realRun").path("agentVerdicts").toString().contains("SPEC"), with.path("realRun").toString());

            RoleModel off = new RoleModel();
            JsonNode without = runFlow(false, off, s);
            assertFalse(without.path("config").path("agentA").asBoolean() || without.path("config").path("agentMerged").asBoolean());
            assertFalse(off.roles.contains("judge-merged"), "關掉就不呼叫：" + off.roles);
            assertTrue(without.path("realRun").path("agentVerdicts").isMissingNode(), without.path("realRun").toString());
        } finally {
            s.stop(0);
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
