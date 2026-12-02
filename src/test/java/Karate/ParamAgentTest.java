package Karate;

import Karate.tools.ParamCandidateFinder;
import Karate.tools.ParamRowValidator;
import Karate.tools.ParamTable;
import Karate.tools.SkeletonMerger;
import Karate.tools.StatusSets;
import Karate.tools.SwaggerConstraintAnalyzer;
import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;
import Karate.tools.SwaggerSpec;
import Karate.tools.TestRow;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** 參數 Agent：工具驗證、LangChain4j 的工具呼叫迴圈、失敗時的程式補齊。不呼叫真的 LLM。 */
class ParamAgentTest {

    private static final String SWAGGER = """
            {"openapi":"3.0.0","paths":{
              "/pets/{id}":{"get":{"summary":"get pet","parameters":[
                 {"name":"id","in":"path","required":true,"schema":{"type":"integer","minimum":1,"maximum":100}},
                 {"name":"status","in":"query","schema":{"type":"string","enum":["available","sold"]}}],
                 "responses":{}}},
              "/health":{"get":{"responses":{}}}}}
            """;

    private static SwaggerSpec spec() { return SwaggerSpec.parse(SWAGGER); }

    private static Map<String, SwaggerConstraintAnalyzer.EndpointStrategy> strategies() {
        return new SwaggerConstraintAnalyzer().decideStrategies(SWAGGER);
    }

    /** 按照腳本依序回應的假模型；記下每次請求，用來檢查工具的回傳有送回給模型。 */
    static class ScriptedModel implements ChatModel {
        final Deque<AiMessage> script = new ArrayDeque<>();
        final List<ChatRequest> requests = new ArrayList<>();

        ScriptedModel callTool(String name, String argsJson) {
            script.add(AiMessage.from(List.of(ToolExecutionRequest.builder()
                    .id("t" + script.size()).name(name).arguments(argsJson).build())));
            return this;
        }

        ScriptedModel say(String text) {
            script.add(AiMessage.from(text));
            return this;
        }

        @Override
        public ChatResponse doChat(ChatRequest request) {
            requests.add(request);
            AiMessage next = script.isEmpty() ? AiMessage.from("完成") : script.poll();
            return ChatResponse.builder().aiMessage(next).build();
        }

        /** 最後一次有工具結果的請求：之後可能還有別的端點的對話。 */
        List<String> toolResults() {
            for (int i = requests.size() - 1; i >= 0; i--) {
                List<String> results = requests.get(i).messages().stream()
                        .filter(m -> m instanceof ToolExecutionResultMessage)
                        .map(m -> ((ToolExecutionResultMessage) m).text())
                        .collect(Collectors.toList());
                if (!results.isEmpty()) return results;
            }
            return List.of();
        }
    }

    private static String args(String json) {
        return "{\"rowsJson\":" + new com.fasterxml.jackson.databind.node.TextNode(json) + "}";
    }

    @Test
    void agentUsesToolsAndBadRowsAreRejected() {
        ScriptedModel model = new ScriptedModel()
                .callTool("getEndpointSpec", "{}")
                .callTool("findCandidates", "{\"paramName\":\"id\"}")
                .callTool("checkValue", "{\"paramName\":\"id\",\"value\":\"999\"}")
                .callTool("submitRows", args("""
                        [{"class":"POSITIVE","values":{"id":"50","status":"sold"},"source":"swagger"},
                         {"class":"POSITIVE","values":{"id":"999"},"source":"llm"},
                         {"class":"NEG_4XX","values":{"id":"999","status":"nope"},"violated":"x","source":"llm"},
                         {"class":"NEG_4XX","values":{"id":"0"},"violated":"id 太小","source":"swagger"},
                         {"class":"NEG_5XX","values":{"id":"1"},"source":"llm"},
                         {"class":"POSITIVE","values":{"nope":"1"},"source":"llm"}]"""))
                .say("完成");

        ParamTable table = new ParamAgent(model).generate(SWAGGER, strategies(), "", "", null);

        List<String> results = model.toolResults();
        assertEquals(4, results.size());
        assertTrue(results.get(0).contains("\"maximum\":100"), results.get(0));
        assertTrue(results.get(1).contains("BVA"), results.get(1));
        assertTrue(results.get(2).startsWith("INVALID"), results.get(2));
        assertTrue(results.get(3).contains("接受 2 列"), results.get(3));
        assertTrue(results.get(3).contains("POSITIVE 不能違反約束"), results.get(3));
        assertTrue(results.get(3).contains("一列只能違反一個參數"), results.get(3));
        assertTrue(results.get(3).contains("不能產生 NEG_5XX"), results.get(3));

        List<TestRow> pos = table.find("GET /pets/{id}", TestRow.POSITIVE);
        List<TestRow> neg = table.find("GET /pets/{id}", TestRow.NEG_4XX);
        assertEquals("swagger", pos.get(0).source());
        assertEquals("available", neg.get(0).values().get("status"), "沒給的參數要補合法值");
        assertTrue(neg.get(0).violated().contains("小於最小值"), "違反原因用程式算的");
        assertTrue(table.find("GET /pets/{id}", TestRow.NEG_5XX).isEmpty());

        // 每一列都要真的符合宣告的類別
        SwaggerSpec.Endpoint ep = spec().endpoint("GET /pets/{id}");
        for (TestRow r : pos)
            ep.params.forEach(p -> assertNull(p.validate(r.values().get(p.name)), r.toString()));
        for (TestRow r : neg)
            assertEquals(1, ep.params.stream().filter(p -> p.validate(r.values().get(p.name)) != null).count(), r.toString());
        assertTrue(pos.size() >= 3 && neg.size() >= 3, "列數不足時程式補齊：" + table.summary());
    }

    @Test
    void agentCanDeclareParamsEvenWhenSwaggerListsNone() {
        String declare = "{\"name\":\"verbose\",\"in\":\"query\",\"type\":\"boolean\",\"evidence\":\"端點說明提到\"}";
        ScriptedModel model = new ScriptedModel()
                .say("完成")    // /pets/{id}
                .callTool("declareParam", "{\"paramJson\":" + new com.fasterxml.jackson.databind.node.TextNode(declare) + "}")
                .say("完成");

        ParamTable table = new ParamAgent(model).generate(SWAGGER, strategies(), "", "", null);

        assertEquals(1, table.declared().size(), model.toolResults().toString());
        assertEquals("GET /health", table.declared().get(0).endpointKey());
        assertTrue(model.toolResults().get(0).contains("布林"), "要回傳程式依規則產生的候選值：" + model.toolResults());
        assertTrue(table.confirmed().isEmpty(), "還沒有 HTTP 驗證就不算確認");
    }

    @Test
    void withoutAModelNothingIsDeclared() {
        assertTrue(new ParamAgent(null).generate(SWAGGER, strategies(), "", "", null).declared().isEmpty());
    }

    @Test
    void malformedRowsJsonIsReportedBackToTheAgent() {
        ScriptedModel model = new ScriptedModel().callTool("submitRows", args("not json")).say("完成");
        new ParamAgent(model).generate(SWAGGER, strategies(), "", "", null);
        assertTrue(model.toolResults().get(0).startsWith("ERROR"), model.toolResults().get(0));
    }

    @Test
    void agentFailureFallsBackToProgramCandidates() {
        ChatModel broken = new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest request) {
                throw new RuntimeException("model down");
            }
        };
        ParamTable table = new ParamAgent(broken).generate(SWAGGER, strategies(), "", "", null);
        assertTrue(table.find("GET /pets/{id}", TestRow.POSITIVE).size() >= 3, table.summary());
        assertTrue(table.find("GET /pets/{id}", TestRow.NEG_4XX).size() >= 3, table.summary());
        assertTrue(table.find("GET /health", TestRow.POSITIVE).isEmpty(), "沒有參數的端點不用設計");
    }

    @Test
    void worksWithoutAnyModel() {
        ParamTable table = new ParamAgent(null).generate(SWAGGER, strategies(), "", "", null);
        assertFalse(table.isEmpty());
        assertTrue(table.rows().stream().allMatch(r -> "program".equals(r.source())));
    }

    // ── 候選值與驗證規則 ────────────────────────────────────────────────────

    @Test
    void candidatesFollowBoundaryValueAnalysis() {
        ParamConstraint p = spec().endpoint("GET /pets/{id}").param("id");
        Map<String, ParamCandidateFinder.Kind> c = ParamCandidateFinder.find(p).stream()
                .collect(Collectors.toMap(ParamCandidateFinder.Candidate::value, ParamCandidateFinder.Candidate::kind));
        for (String v : List.of("1", "50", "100")) assertEquals(ParamCandidateFinder.Kind.VALID, c.get(v), v);
        for (String v : List.of("0", "101", "abc")) assertEquals(ParamCandidateFinder.Kind.INVALID, c.get(v), v);
        assertEquals(6, c.size(), c.toString());
        assertEquals(ParamCandidateFinder.Kind.NOT_FOUND_GUESS, c.get("nonexistent-zzz-999") == null
                ? ParamCandidateFinder.Kind.NOT_FOUND_GUESS : c.get("nonexistent-zzz-999"));
    }

    @Test
    void candidatesAreAlwaysConsistentWithValidation() {
        List<ParamConstraint> samples = List.of(
                new ParamConstraint("a", "query", true, "string", List.of("X", "y"), null, null, null, null, null),
                new ParamConstraint("b", "query", true, "string", null, null, null, 2, 4, null),
                new ParamConstraint("c", "path", true, "string", null, null, null, null, null, "^[A-Z]{2}$"),
                new ParamConstraint("d", "query", true, "boolean", null, null, null, null, null, null),
                new ParamConstraint("e", "query", true, "number", null, 0.5, 2.5, null, null, null),
                new ParamConstraint("f", "query", true, "string", null, null, null, null, null, null,
                        "uuid", false, false, null, null));
        for (ParamConstraint p : samples) {
            List<ParamCandidateFinder.Candidate> found = ParamCandidateFinder.find(p);
            assertFalse(found.isEmpty(), p.name);
            for (ParamCandidateFinder.Candidate c : found) {
                boolean valid = p.validate(c.value()) == null;
                assertEquals(c.kind() != ParamCandidateFinder.Kind.INVALID, valid, p.name + "=" + c.value());
            }
        }
        assertEquals("BC", ParamCandidateFinder.typical(samples.get(2)));
    }

    @Test
    void validatorRules() {
        SwaggerSpec.Endpoint ep = spec().endpoint("GET /pets/{id}");

        assertTrue(ParamRowValidator.check(ep, "POSITIVE", Map.of("id", "5"), "", "llm", false, false).accepted());
        assertFalse(ParamRowValidator.check(ep, "WEIRD", Map.of("id", "5"), "", "llm", false, false).accepted());
        assertFalse(ParamRowValidator.check(ep, "POSITIVE", Map.of("id", "a/b"), "", "llm", false, false).accepted());
        assertFalse(ParamRowValidator.check(ep, "NEG_4XX", Map.of("id", "it's"), "", "llm", false, false).accepted());

        // 全部合法又沒有聲明不存在：不是負向
        assertFalse(ParamRowValidator.check(ep, "NEG_4XX", Map.of("id", "5"), "", "llm", false, false).accepted());
        assertTrue(ParamRowValidator.check(ep, "NEG_4XX", Map.of("id", "5"), "id: 資源不存在", "llm", false, false).accepted());

        assertFalse(ParamRowValidator.check(ep, "NEG_5XX", Map.of("id", "5"), "", "llm", false, false).accepted());
        assertTrue(ParamRowValidator.check(ep, "NEG_5XX", Map.of("id", "5"), "", "llm", true, false).accepted());

        // 使用者規則優先於 Swagger，但要真的有使用者規則才算
        assertFalse(ParamRowValidator.check(ep, "POSITIVE", Map.of("id", "500"), "", "user", false, false).accepted());
        TestRow user = ParamRowValidator.check(ep, "POSITIVE", Map.of("id", "500"), "", "user", false, true).row();
        assertNotNull(user);
        assertTrue(user.confirmed());
    }

    @Test
    void userRulesMentioning5xxEnableServerErrorRows() {
        ScriptedModel model = new ScriptedModel()
                .callTool("submitRows", args("""
                        [{"class":"NEG_5XX","values":{"id":"1"},"source":"user"}]""")).say("完成");
        ParamTable table = new ParamAgent(model).generate(SWAGGER, strategies(),
                InteractiveValidator.MARKER_USER_ANSWERED + InteractiveValidator.MARKER_USER_CONFIRMED_5XX, "", null);
        assertEquals(1, table.find("GET /pets/{id}", TestRow.NEG_5XX).size());
    }

    // ── 合併 ────────────────────────────────────────────────────────────────

    @Test
    void mergerFillsTableAndAddsMissingNegativeOutline() {
        ParamTable table = new ParamAgent(null).generate(SWAGGER, strategies(), "", "", null);
        String skeleton = """
                Feature: t

                  Scenario Outline: get pet
                    Given path '/pets/<id>'
                    And param status = '<status>'
                    When method get
                    Then %s
                    Examples:
                      | id | status |
                      | 1 | available |
                """.formatted(StatusSets.POSITIVE_MATCH);

        SkeletonMerger.MergeResult r = SkeletonMerger.merge(skeleton, table);

        assertTrue(r.unusedGroups.isEmpty(), r.unusedGroups.toString());
        assertEquals(2, r.merged);
        assertTrue(r.content.contains("Scenario Outline: GET /pets/{id} - NEG_4XX"), r.content);
        assertTrue(r.content.contains("Then " + StatusSets.NEG_4XX_MATCH), r.content);
        assertTrue(r.content.contains("| 101 | available |"), r.content);
    }
}
