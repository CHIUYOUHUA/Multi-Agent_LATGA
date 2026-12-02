package Karate;

import FileChooser.MultiFileChooser.FileData;
import Karate.tools.*;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** Karate 資料夾逐檔檢查時發現的問題（覆蓋率、偵測器、驗證器、合併、問答、探測）。 */
class KarateFolderReviewTest {

    private static final String POS = StatusSets.POSITIVE_MATCH;
    private static HttpServer server;
    private static String base;
    private static final AtomicInteger REQUESTS = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            REQUESTS.incrementAndGet();
            int status = ex.getRequestURI().getPath().equals("/missing") ? 404 : 200;
            ex.sendResponseHeaders(status, -1);
            ex.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    private static final String SWAGGER = """
            {"openapi":"3.0.0","paths":{
              "/pets":{"get":{"operationId":"listPets","responses":{}},"post":{"responses":{}}},
              "/pets/{id}":{"get":{"responses":{}},"delete":{"responses":{}}},
              "/pets/findByStatus":{"get":{"responses":{}}},
              "/petstore":{"get":{"responses":{}}},
              "/budget":{"put":{"requestBody":{"content":{"application/json":{"schema":{"type":"object",
                  "properties":{"budget":{"type":"integer"}}}}}},"responses":{}}}}}
            """;

    private static String scenario(String name, String path, String method) {
        return "  Scenario: " + name + "\n    Given path '" + path + "'\n    When method " + method + "\n    Then " + POS + "\n";
    }

    // ── 步驟 11 覆蓋率 ──────────────────────────────────────────────────────

    @Test
    void coverageCountsMethodAndWholePath() {
        String script = "Feature: t\n" + scenario("list", "/pets", "get")
                + "  Scenario Outline: one\n    Given path '/pets/<id>'\n    When method get\n    Then " + POS
                + "\n    Examples:\n      | id |\n      | 1 |\n";
        KarateCoverageReporter.CoverageReport r = new KarateCoverageReporter().analyze(script, SWAGGER);
        assertEquals(List.of("GET /pets", "GET /pets/{id}"), r.coveredEndpoints);
        assertTrue(r.missingEndpoints.contains("POST /pets"), "只有 GET 不算涵蓋 POST");
        assertTrue(r.missingEndpoints.contains("GET /petstore"), "/pets 不算涵蓋 /petstore");
        assertTrue(r.missingEndpoints.contains("GET /pets/findByStatus"), "<id> 不算涵蓋固定路徑");
    }

    @Test
    void coverageUnderstandsConcreteValuesPrefixesAndSegments() {
        String script = "Feature: t\n" + scenario("value", "/pets/123", "delete")
                + scenario("prefix", "/api/v3/petstore", "GET")
                + "  Scenario: fixed\n    Given path '/pets/findByStatus'\n    When method get\n    Then " + POS + "\n"
                + "  Scenario: seg\n    Given path 'pets', id\n    When method get\n    Then " + POS + "\n";
        List<String> covered = new KarateCoverageReporter().analyze(script, SWAGGER).coveredEndpoints;
        assertTrue(covered.contains("DELETE /pets/{id}"), covered.toString());
        assertTrue(covered.contains("GET /petstore"), covered.toString());
        assertTrue(covered.contains("GET /pets/findByStatus"), covered.toString());
        assertTrue(covered.contains("GET /pets/{id}"), covered.toString());
    }

    // ── KarataSyntaxDetector：誤報會觸發不必要的 LLM 修正 ───────────────────

    private static List<String> problemTypes(String script) {
        return new KarataSyntaxDetector().detect(script).problems.stream()
                .map(p -> p.type + ":" + p.description).collect(Collectors.toList());
    }

    @Test
    void detectorAcceptsTheEmbeddedPathFormTheGeneratorRequires() {
        List<String> found = problemTypes("Feature: t\n  Scenario Outline: a\n    Given path '/breed/<breed>/images'\n"
                + "    When method get\n    Then " + POS + "\n    Examples:\n      | breed |\n      | hound |\n");
        assertTrue(found.isEmpty(), found.toString());
    }

    @Test
    void detectorStillFlagsPlaceholderOutsideQuotes() {
        List<String> found = problemTypes("Feature: t\n  Scenario Outline: a\n    Given path '/breed', <breed>\n"
                + "    When method get\n    Then " + POS + "\n    Examples:\n      | breed |\n      | hound |\n");
        assertTrue(found.stream().anyMatch(s -> s.startsWith("path參數缺少引號")), found.toString());
    }

    @Test
    void detectorHasNoFalsePositivesOnLegalKarate() {
        String script = "Feature: t\n"
                + "  Scenario: user's pet list\n"           // 標題有撇號
                + "    # don't touch\n"                       // 註解有撇號
                + "    Given path '/a'\n"
                + "    And request\n      \"\"\"\n      {\n        \"it's\": 1\n      }\n      \"\"\"\n"  // docstring
                + "    When method post\n    Then " + POS + "\n"
                + "    * def id = response.id\n"
                + "    * def twice = function(x){ return x * 2 }\n"     // 合法 JS
                + "    * if (id > 0) karate.log(twice(id))\n"           // 合法 Karate
                + "    Given path '/a/' + id\n"                         // 串接呼叫
                + "    When method get\n    Then " + POS + "\n";
        List<String> found = problemTypes(script);
        assertTrue(found.isEmpty(), found.toString());
    }

    @Test
    void detectorGivesFixableAdviceAboutCellsAndStatus() {
        List<String> found = problemTypes("Feature: t\n  Scenario Outline: a\n    Given path '/a/<x>'\n    When method get\n"
                + "    Then status 200\n    Examples:\n      | x |\n      | !bad |\n");
        String joined = String.join("\n", found);
        assertTrue(joined.contains("等價劃分-狀態碼未區分"), joined);
        assertFalse(joined.contains("expectedStatus"), "腳本規則禁止 expectedStatus，不能這樣建議\n" + joined);

        // 4xx 斷言配無效值是正確的；純數字也不算無效值
        assertTrue(problemTypes("Feature: t\n  Scenario Outline: a\n    Given path '/a/<x>'\n    When method get\n"
                + "    Then status 404\n    Examples:\n      | x |\n      | !bad |\n")
                .stream().noneMatch(s -> s.startsWith("等價劃分-狀態碼未區分")));
        assertTrue(problemTypes("Feature: t\n  Scenario Outline: a\n    Given path '/a/<x>'\n    When method get\n"
                + "    Then status 200\n    Examples:\n      | x |\n      | 123 |\n")
                .stream().noneMatch(s -> s.startsWith("等價劃分-狀態碼未區分")));
    }

    // ── SwaggerBasedValidator ──────────────────────────────────────────────

    private static List<String> validatorIssues(String script) {
        return new SwaggerBasedValidator().validate(script, SWAGGER).issues.stream()
                .map(i -> i.type + ":" + i.description).collect(Collectors.toList());
    }

    @Test
    void validatorChecksMethodAgainstTheRightPath() {
        // /pets/{id} 沒有 post；舊版用 3000 字元視窗掃，會把隔壁路徑的 post 算進來
        List<String> found = validatorIssues("Feature: t\n" + scenario("a", "/pets/1", "post"));
        assertTrue(found.stream().anyMatch(s -> s.startsWith("URL不在Swagger中")), found.toString());
    }

    @Test
    void validatorDoesNotConfuseBudgetWithGet() {
        // "budget": 含 get: 這個字尾，舊版會以為 /budget 有 GET
        List<String> found = validatorIssues("Feature: t\n" + scenario("a", "/budget", "get"));
        assertTrue(found.stream().anyMatch(s -> s.startsWith("URL不在Swagger中")), found.toString());
    }

    @Test
    void validatorAcceptsPrefixUppercaseMethodAndLegalPathForms() {
        String script = "Feature: t\n" + scenario("prefix", "/api/v3/pets", "get")
                + scenario("upper", "/pets", "POST")
                + "  Scenario: path words in title\n    # the path must be fine\n    Given path '/pets'\n    When method get\n    Then " + POS + "\n"
                + "  Scenario: chain\n    Given path '/pets'\n    When method post\n    Then " + POS
                + "\n    * def id = response.id\n    Given path '/pets/' + id\n    When method get\n    Then " + POS + "\n";
        List<String> found = validatorIssues(script);
        assertTrue(found.isEmpty(), found.toString());
        SwaggerBasedValidator.CoverageInfo c = new SwaggerBasedValidator().validate(script, SWAGGER).coverage;
        assertEquals(7, c.totalEndpoints);
        assertTrue(c.uncoveredEndpoints.contains("DELETE /pets/{id}"), c.uncoveredEndpoints.toString());
        assertFalse(c.uncoveredEndpoints.contains("POST /pets"), c.uncoveredEndpoints.toString());
    }

    // ── ApiOperationExtractor ──────────────────────────────────────────────

    private static List<String> operations(String fileName, String content) {
        return new ApiOperationExtractor().extractApiOperations(List.of(new FileData(fileName, content)))
                .getOperations().stream().map(ApiOperationExtractor.ApiOperation::getFullSignature)
                .collect(Collectors.toList());
    }

    @Test
    void extractorHandlesSwagger2AndYamlNamedSwagger() {
        String swagger2 = """
                {"swagger":"2.0","paths":{"/a":{"get":{"responses":{"200":{"description":"ok",
                  "schema":{"type":"object","properties":{"x":{"type":"object","properties":{"y":{"type":"string"}}}}}}}},
                  "post":{"responses":{"201":{"description":"ok"}}}},
                  "/b/{id}":{"delete":{"responses":{"204":{"description":"ok"}}}}},"definitions":{}}
                """;
        assertEquals(List.of("GET /a", "POST /a", "DELETE /b/{id}"), operations("api.json", swagger2));

        String yaml = "openapi: 3.0.0\npaths:\n  '/q':\n    get:\n      responses: {}\n";
        assertEquals(List.of("GET /q"), operations("my-swagger.yaml", yaml), "檔名含 swagger 的 YAML");
    }

    @Test
    void sameOperationsInSwaggerAndOdgAreNotAWarning() {
        String swagger = "{\"openapi\":\"3.0.0\",\"paths\":{\"/a\":{\"get\":{\"responses\":{\"200\":{\"description\":\"ok\"}}}},"
                + "\"/b\":{\"get\":{\"responses\":{\"200\":{\"description\":\"ok\"}}}}}}";
        String odg = "{\"nodes\":[{\"id\":1,\"label\":\"GET /a\"},{\"id\":2,\"label\":\"GET /b\"}],\"edges\":[]}";
        ApiOperationExtractor.ApiAnalysisResult r = new ApiOperationExtractor()
                .extractApiOperations(List.of(new FileData("api.json", swagger), new FileData("odg.json", odg)));
        assertEquals(2, r.getOperations().size());
        assertTrue(r.getWarnings().stream().noneMatch(w -> w.contains("重複")), "ODG 列出 Swagger 的操作是正常的：" + r.getWarnings());
    }

    @Test
    void extractorKeepsOperationId() {
        ApiOperationExtractor.ApiOperation op = new ApiOperationExtractor()
                .extractApiOperations(List.of(new FileData("s.json", SWAGGER))).getOperations().get(0);
        assertEquals("listPets", op.getOperationId());
    }

    // ── KarateMerger（output/merge 的合併功能） ─────────────────────────────

    private static String featureFile(String name, String url, String path) {
        return "Feature: " + name + "\n\nBackground:\n  * url '" + url + "'\n\n"
                + "  Scenario Outline: get\n    Given path '" + path + "/<id>'\n    And param id = 1\n"
                + "    When method get\n    Then " + POS + "\n    Examples:\n      | id |\n      | 7 |\n\n"
                + "  Scenario: fixed\n    Given path '/id/list'\n    And param id = 2\n"
                + "    When method delete\n    Then " + POS + "\n";
    }

    @Test
    void mergerNeverSendsRealRequests() {
        int before = REQUESTS.get();
        KarateMerger.MergeResult r = new KarateMerger().mergeKarateFiles(
                featureFile("A", base, "/a"), featureFile("B", base, "/b"));
        assertTrue(r.isSuccess(), r.getSummary());
        assertEquals(before, REQUESTS.get(), "語法驗證不應該打 API（腳本裡有 DELETE）");
    }

    @Test
    void mergerDoesNotRewriteSteps() {
        String merged = new KarateMerger().mergeKarateFiles(
                featureFile("A", base, "/a"), featureFile("B", base, "/b")).getMergedContent();
        assertTrue(merged.contains("And param id = 1"), merged);
        assertTrue(merged.contains("Given path '/id/list'"), "同名的固定路徑片段不能被改成 <id>\n" + merged);
        assertFalse(merged.contains("/<id>/list"), merged);
    }

    @Test
    void mergerDeduplicatesBackgroundAndWarnsOnDifferentUrl() {
        KarateMerger.MergeResult same = new KarateMerger().mergeKarateFiles(
                featureFile("A", base, "/a"), featureFile("B", base, "/b"));
        assertEquals(2, same.getMergedContent().split("\\* url", -1).length, same.getMergedContent());

        KarateMerger.MergeResult diff = new KarateMerger().mergeKarateFiles(
                featureFile("A", base, "/a"), featureFile("B", "http://127.0.0.1:1", "/b"));
        assertTrue(diff.getWarnings().stream().anyMatch(w -> w.contains("url")), diff.getWarnings().toString());
    }

    @Test
    void mergerReportsInvalidResultAsFailure() {
        String broken = "Feature: broken\n\n  Scenario: a\n    Given path '/a'\n    Examples:\n      | x |\n      | 1 |\n";
        KarateMerger.MergeResult r = new KarateMerger().mergeKarateFiles(featureFile("A", base, "/a"), broken);
        assertFalse(r.isSuccess(), "語法不對的合併結果不能回報成功");
        assertFalse(r.getErrors().isEmpty());
    }

    @Test
    void mergingThreeFilesHasStatistics() {
        KarateMerger.MergeResult r = new KarateMerger().mergeMultipleKarateFiles(List.of(
                featureFile("A", base, "/a"), featureFile("B", base, "/b"), featureFile("C", base, "/c")),
                KarateMerger.MergeConfig.quickMerge());
        assertTrue(r.isSuccess(), r.getMessage());
        assertNotNull(r.getStatistics(), "LATGAController 會直接讀 getStatistics()，null 會讓三個檔案以上的合併當掉");
        assertEquals(6, r.getStatistics().getTotalScenarios());
        assertEquals(3, r.getStatistics().getSourceFileCount());
    }

    // ── TestCaseVerification ───────────────────────────────────────────────

    @Test
    void phaseOneIsADryRun() {
        int before = REQUESTS.get();
        TestCaseVerification v = new TestCaseVerification(null);
        TestCaseVerification.ValidationResult ok = v.performPhase1Validation(featureFile("A", base, "/a"));
        assertTrue(ok.isSuccess());
        assertEquals(before, REQUESTS.get(), "A 線的語法檢查不應該打 API");
        assertFalse(v.performPhase1Validation(
                "Feature: b\n  Scenario: a\n    Given path '/a'\n    Examples:\n      | x |\n      | 1 |\n").isSuccess());
    }

    // ── InteractiveValidator 問答 ──────────────────────────────────────────

    private static ChatModel llm(String text) {
        return new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
            }
        };
    }

    /** 跑一次問答：前端用 answer-ep 的格式送答案。 */
    private static String runQa(String llmQuestions, String answer) throws Exception {
        String sessionId = "t" + System.nanoTime();
        Thread frontend = new Thread(() -> {
            try {
                while (InteractiveValidator.getSession(sessionId) == null) Thread.sleep(20);
                if (answer == null) InteractiveValidator.skipSession(sessionId);
                else InteractiveValidator.submitAnswer(sessionId, "Q1", answer);
            } catch (InterruptedException ignored) {}
        });
        frontend.start();
        String enriched = new InteractiveValidator(llm(llmQuestions)).runGlobalQaSession(
                "", List.of(new FileData("swagger.json", SWAGGER)), sessionId, 20, 0);
        frontend.join();
        return enriched;
    }

    private static final String QUESTIONS =
            "前言說明 Question: not|a|question\n"
            + "Q1|invalid|問題|提示|OPT:notFound:不存在: 回 404:NEGATIVE_4XX,OPT:badFormat:格式錯誤:NEGATIVE_4XX,OPT:crash:DB 掛掉:NEGATIVE_5XX\n";

    @Test
    void optionLabelMayContainColonAndAllSelectedOptionsReachThePrompt() throws Exception {
        String enriched = runQa(QUESTIONS, "另外 id=0 也不行 [EP類別:NEGATIVE_4XX] [選項:notFound,badFormat]");
        assertTrue(enriched.contains("不存在: 回 404"), "label 含冒號的選項不能消失\n" + enriched);
        assertTrue(enriched.contains("格式錯誤"), "多選的第二個選項不能遺失");
        assertTrue(enriched.contains("另外 id=0 也不行"), "使用者自己打的補充不能遺失");
    }

    @Test
    void only5xxConfirmedByTheUserEnablesServerErrorRows() throws Exception {
        String no5xx = runQa(QUESTIONS, "[EP類別:NEGATIVE_4XX] [選項:notFound]");
        assertTrue(no5xx.contains(InteractiveValidator.MARKER_USER_ANSWERED));
        assertFalse(no5xx.contains(InteractiveValidator.MARKER_USER_CONFIRMED_5XX), "prompt 固定含 5xx 字樣，不能算使用者確認");

        String yes5xx = runQa(QUESTIONS, "[EP類別:NEGATIVE_5XX] [選項:crash]");
        assertTrue(yes5xx.contains(InteractiveValidator.MARKER_USER_CONFIRMED_5XX));

        String skipped = runQa(QUESTIONS, null);
        assertFalse(skipped.contains(InteractiveValidator.MARKER_USER_ANSWERED), "跳過問答不算有使用者規則");
    }

    // ── HttpProbeValidator（Karate 引擎失敗時的備援） ────────────────────────

    @Test
    void fallbackProbeSeesAssertionsOfPlainScenarios() {
        HttpProbeValidator.ProbeReport r = new HttpProbeValidator().probe(
                "Feature: t\n\nBackground:\n  * url '" + base + "'\n\n" + scenario("gone", "/missing", "get"));
        assertTrue(r.networkAvailable);
        assertEquals(1, r.mismatches.size(), "404 配 2xx 斷言要算 mismatch");
        assertEquals(404, r.mismatches.get(0).actualStatusCode);
    }

    @Test
    void fallbackProbeJudgesNetworkByTheApiItself() {
        HttpProbeValidator.ProbeReport down = new HttpProbeValidator().probe(
                "Feature: t\n\nBackground:\n  Given url 'http://127.0.0.1:1'\n\n" + scenario("a", "/a", "get"));
        assertFalse(down.networkAvailable, "API 連不上就是連不上，和 google.com 無關");
        HttpProbeValidator.ProbeReport up = new HttpProbeValidator().probe(
                "Feature: t\n\nBackground:\n  Given url '" + base + "'\n\n" + scenario("a", "/a", "get"));
        assertTrue(up.networkAvailable);
        assertEquals(1, up.results.size());
    }

    @Test
    void scenarioExtractorDoesNotPutTagIntoBackground() {
        String bg = new ScenarioExtractor().extractBackground(
                "Feature: t\n\nBackground:\n  * url 'x'\n\n  @smoke\n  Scenario: a\n    Given path '/a'\n");
        assertEquals("* url 'x'", bg.trim());
    }

    @Test
    void paramAgentUsesMarkersNotKeywords() {
        String swagger = "{\"openapi\":\"3.0.0\",\"paths\":{\"/p/{id}\":{\"get\":{\"parameters\":[{\"name\":\"id\",\"in\":\"path\","
                + "\"required\":true,\"schema\":{\"type\":\"integer\",\"minimum\":1}}],\"responses\":{}}}}}";
        assertFalse(ParamAgent.userConfirmed5xx("硬性規則：5xx 只在 500 時產生"));
        assertTrue(ParamAgent.userConfirmed5xx(InteractiveValidator.MARKER_USER_CONFIRMED_5XX));
        assertFalse(ParamAgent.hasRealUserRules("硬性規則"));
        assertTrue(ParamAgent.hasRealUserRules(InteractiveValidator.MARKER_USER_ANSWERED));
        assertTrue(Set.of(new SwaggerConstraintAnalyzer().decideStrategies(swagger).keySet().toArray()).contains("GET /p/{id}"));
    }
}
