package Karate.tools;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 修復工具（KarateScriptFixer / ScenarioLLMFixer）與清理器（ScenarioCleaner）。 */
class RepairToolsTest {

    private static final String POS = StatusSets.POSITIVE_MATCH;
    private static final String N4 = StatusSets.NEG_4XX_MATCH;
    private static final String N5 = StatusSets.NEG_5XX_MATCH;
    private final KarateScriptFixer fixer = new KarateScriptFixer();

    private static String feature(String... scenarioLines) {
        return "Feature: t\n\nBackground:\n  * url 'http://x'\n\n" + String.join("\n", scenarioLines) + "\n";
    }

    private String fix(String content) {
        KarateScriptFixer.FixResult r = fixer.fixKarateScript(content);
        assertTrue(r.isSuccess());
        return r.getFixedContent();
    }

    // ── KarateScriptFixer ──────────────────────────────────────────────────

    @Test
    void fixerKeepsStandardStatusSets() {
        String out = fix(feature(
                "  Scenario Outline: nameless",
                "    Given path '/a/<id>'", "    When method get", "    Then " + N4,
                "    Examples:", "      | id |", "      | 1 |",
                "  Scenario Outline: other",
                "    Given path '/b/<id>'", "    When method get", "    Then " + N5,
                "    Examples:", "      | id |", "      | 2 |"));
        assertTrue(out.contains("Then " + N4), out);
        assertTrue(out.contains("Then " + N5), out);
        assertFalse(out.contains("402"), out);
    }

    @Test
    void fixerExpandsPartialListsWithoutMixingClasses() {
        String out = fix(feature(
                "  Scenario: a", "    Given path '/a'", "    When method get", "    Then status 404",
                "  Scenario: b", "    Given path '/b'", "    When method get", "    Then match [500] contains responseStatus",
                "  Scenario: c", "    Given path '/c'", "    When method get", "    Then status 200"));
        assertTrue(out.contains("Then " + N4));
        assertTrue(out.contains("Then " + N5));
        assertTrue(out.contains("Then " + POS));
    }

    @Test
    void fixerKeepsPostBodyDocString() {
        String out = fix(feature(
                "  Scenario: create", "    Given path '/pets'", "    And request",
                "      \"\"\"", "      {\"name\":\"a\"}", "      \"\"\"",
                "    When method post", "    Then " + POS));
        assertTrue(out.contains("{\"name\":\"a\"}"), out);
        assertEquals(2, out.split("\"\"\"", -1).length - 1, out);
    }

    @Test
    void fixerRemovesDocStringThatIsNotPartOfAStep() {
        String out = fix("Feature: t\n\n\"\"\"\nLLM 的說明文字\n\"\"\"\n\nBackground:\n  * url 'http://x'\n\n"
                + "  Scenario: a\n    Given path '/a'\n    When method get\n    Then " + POS + "\n");
        assertFalse(out.contains("LLM 的說明文字"), out);
    }

    @Test
    void fixerDoesNotTurnGivenUrlBackgroundIntoScenario() {
        String out = fix("Feature: t\n\nBackground:\n  Given url 'http://x'\n\n"
                + "  Scenario: a\n    Given path '/a'\n    When method get\n    Then " + POS + "\n");
        assertFalse(out.contains("auto-generated"), out);
        assertTrue(out.contains("Given url 'http://x'"), out);
        assertTrue(out.indexOf("Given url") < out.indexOf("Scenario: a"), out);
    }

    @Test
    void fixerDoesNotSplitChainedCalls() {
        String out = fix(feature(
                "  Scenario: chain", "    Given path '/a'", "    When method post", "    Then " + POS,
                "    * def id = response.id", "    Given path '/a/' + id", "    When method get", "    Then " + POS));
        assertEquals(1, out.split("Scenario", -1).length - 1, out);
    }

    @Test
    void fixerStillSplitsScenarioCrammedWithSeveralEndpoints() {
        String out = fix(feature(
                "  Scenario: crammed", "    Given path '/a'", "    When method get", "    Then " + POS,
                "    Given path '/b'", "    When method get", "    Then " + POS));
        assertEquals(2, out.split("Scenario", -1).length - 1, out);
    }

    @Test
    void fixerKeepsScenarioTagAfterExamples() {
        String out = fix(feature(
                "  #001", "  Scenario Outline: a", "    Given path '/a/<id>'", "    When method get", "    Then " + POS,
                "    Examples:", "      | id |", "      | 1 |",
                "  #002", "  Scenario: b", "    Given path '/b'", "    When method get", "    Then " + POS));
        assertTrue(out.contains("#002"), out);
    }

    @Test
    void fixerStillRemovesCommentInsideExamplesTable() {
        String out = fix(feature(
                "  Scenario Outline: a", "    Given path '/a/<id>'", "    When method get", "    Then " + POS,
                "    Examples:", "      | id |", "      # 典型值", "      | 1 |"));
        assertFalse(out.contains("典型值"), out);
        assertTrue(out.contains("| 1 |"), out);
    }

    @Test
    void fixerDoesNotShiftTableColumns() {
        String out = fix(feature(
                "  Scenario Outline: a", "    Given path '/a/<x>/<y>/<z>'", "    When method get", "    Then " + POS,
                "    Examples:", "      | x | y | z |", "      | 1 |   | 3 |"));
        assertTrue(out.contains("| 1 |  | 3 |"), out);
    }

    @Test
    void fixerRewritesSegmentedPathToEmbeddedForm() {
        String out = fix(feature(
                "  Scenario Outline: a", "    Given path '/a', <id>, 'b', name", "    When method get", "    Then " + POS,
                "    Examples:", "      | id | name |", "      | 1 | x |"));
        assertTrue(out.contains("Given path '/a/<id>/b/<name>'"), out);
    }

    @Test
    void formatOnlyDoesNotFlipAssertionByName() {
        String script = feature("  Scenario Outline: get item invalid name", "    Given path '/a/<id>'",
                "    When method get", "    Then " + POS, "    Examples:", "      | id |", "      | 1 |");
        assertTrue(fixer.fixFormatOnly(script).getFixedContent().contains("Then " + POS));
        assertFalse(fix(script).contains("Then " + POS), "完整 Fixer 才會依名稱翻轉");
    }

    // ── ScenarioLLMFixer ───────────────────────────────────────────────────

    private static ChatModel llmReturning(String text) {
        return new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
            }
        };
    }

    private static Map<String, String> map(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    @Test
    void llmFixerKeepsBackgroundHeaderAllStepsAndOriginalOrder() {
        String out = new ScenarioLLMFixer(llmReturning("```karate\nScenario: broken\n  Given path '/fixed'\n```"))
                .fixProblematicScenarios(
                        map("good", "Scenario: good\n  Given path '/g'"),
                        map("broken", "Scenario: broken\n  Given path '/b'"),
                        Map.of("broken", List.of("x")), "",
                        "* url 'http://x'\n* def token = 'abc'",
                        List.of("broken", "good"));
        assertTrue(out.startsWith("Background:\n"), out);
        assertTrue(out.contains("* def token = 'abc'"), out);
        assertTrue(out.indexOf("Scenario: broken") < out.indexOf("Scenario: good"), out);
        assertTrue(out.contains("/fixed"), out);
        assertFalse(out.contains("```"), out);
    }

    @Test
    void llmFixerKeepsScenarioWhenLlmOmitsIt() {
        String out = new ScenarioLLMFixer(llmReturning("抱歉，我無法修正。"))
                .fixProblematicScenarios(map(), map("broken", "Scenario: broken\n  Given path '/b'"),
                        Map.of(), "", "");
        assertTrue(out.contains("Scenario: broken"), out);
    }

    @Test
    void llmFixerStateDoesNotLeakBetweenRuns() {
        ScenarioLLMFixer f = new ScenarioLLMFixer(llmReturning(""));
        String body = "Scenario Outline: s\n  Given path '/a/<x>'\n  Examples:\n    | x |\n    | 1 |";
        f.fixProblematicScenarios(map("s", "Scenario Outline: s\n  Given path '/a/<x>'\n  Examples:\n    | x |\n    | 1 | # 舊註解"),
                map(), Map.of(), "", "");
        String second = f.fixProblematicScenarios(map("s", body), map(), Map.of(), "", "");
        assertFalse(second.contains("舊註解"), second);
    }

    // ── ScenarioCleaner ────────────────────────────────────────────────────

    private static final Set<String> SWAGGER = Set.of("/pets", "/pets/{id}", "/img/{name}.jpg");

    private static String scenario(String title, String... steps) {
        return "  Scenario: " + title + "\n    " + String.join("\n    ", steps) + "\n";
    }

    @Test
    void removesOnlyEndpointsThatDoNotExist() {
        String ghost = scenario("ghost", "Given path '/ghost'", "When method get", "Then " + POS);
        String real = scenario("real", "Given path '/pets/<id>'", "When method get", "Then " + POS);
        String prefixed = scenario("prefixed", "Given path '/api/v3/pets'", "When method get", "Then " + POS);
        String concrete = scenario("concrete", "Given path '/pets/123'", "When method get", "Then " + POS);
        String suffix = scenario("suffix", "Given path '/img/<n>.jpg'", "When method get", "Then " + POS);
        String concat = scenario("concat", "Given path '/unknown/' + id", "When method get", "Then " + POS);
        String out = ScenarioCleaner.removeNonExistentEndpointScenarios(
                "Feature: t\n" + ghost + real + prefixed + concrete + suffix + concat, SWAGGER);
        assertFalse(out.contains("ghost"), out);
        for (String keep : List.of("real", "prefixed", "concrete", "suffix", "concat"))
            assertTrue(out.contains("Scenario: " + keep), keep + "\n" + out);
    }

    @Test
    void dedupeKeepsScenarioAndDistinguishesMethods() {
        String out = ScenarioCleaner.deduplicateAndValidateScenarios("Feature: t\n"
                + scenario("list", "Given path '/pets'", "When method get", "Then " + POS)
                + scenario("list again", "Given path '/pets'", "When method get", "Then " + POS)
                + scenario("create", "Given path '/pets'", "When method post", "Then " + POS), true);
        assertTrue(out.contains("Scenario: list\n"), out);
        assertFalse(out.contains("list again"), out);
        assertTrue(out.contains("Scenario: create"), out);
    }

    @Test
    void dedupeRemovesNegativeOnlyWhenThereIsNoInput() {
        String out = ScenarioCleaner.deduplicateAndValidateScenarios("Feature: t\n"
                + scenario("no input neg", "Given path '/health'", "When method get", "Then " + N4)
                + scenario("query neg", "Given path '/pets'", "And param limit = -1", "When method get", "Then " + N4), true);
        assertFalse(out.contains("no input neg"), out);
        assertTrue(out.contains("query neg"), out);
    }

    @Test
    void validatedTableValuesSurviveCleanup() {
        String script = "Feature: t\n  Scenario Outline: a\n    Given path '/a/<id>'\n    When method get\n    Then " + POS
                + "\n    Examples:\n      | id |\n      | 500 |\n      | 7 |\n";
        assertTrue(ScenarioCleaner.deduplicateAndValidateScenarios(script, false).contains("| 500 |"));
        assertTrue(ScenarioCleaner.cleanExamplesValues(script, false).contains("| 500 |"));
        assertFalse(ScenarioCleaner.deduplicateAndValidateScenarios(script, true).contains("| 500 |"));
        assertFalse(ScenarioCleaner.cleanExamplesValues(script, true).contains("| 500 |"));
    }

    @Test
    void cleanExamplesStripsQuotesFromEveryCell() {
        assertEquals("| a | b | c |".replace(" |", " |"),
                ScenarioCleaner.cleanExamplesRow("| 'a' | 'b' | 'c' |", true).replaceAll("\\s+", " ").trim());
    }

    @Test
    void mixedAssertionsAreDecidedByName() {
        String out = ScenarioCleaner.splitMixedStatusAssertions(
                "  Scenario: valid one\n    Then match [200, 400] contains responseStatus\n"
                        + "  Scenario: invalid one\n    Then match [200, 400] contains responseStatus\n"
                        + "  Scenario: server down\n    Then match [400, 500] contains responseStatus\n");
        String[] lines = out.split("\n");
        assertTrue(lines[1].endsWith(POS), out);
        assertTrue(lines[3].endsWith(N4), out);
        assertTrue(lines[5].endsWith(N5), out);
    }

    @Test
    void repeatedScenarioNamesAreMadeUnique() {
        FeatureNormalizer.Result r = FeatureNormalizer.uniquifyScenarioNames(
                "  Scenario: x\n  Scenario Outline: x\n  Scenario: y\n");
        assertEquals(1, r.promoted);
        assertTrue(r.content.contains("Scenario Outline: x (2)"), r.content);
    }
}
