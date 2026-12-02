package Karate;

import FileChooser.MultiFileChooser.FileData;
import Karate.tools.KarateExecutor;
import Karate.tools.KarateLogDigest;
import Karate.tools.StatusSets;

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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真的 Karate 引擎 + 本機 HTTP 伺服器（不連外網、不呼叫真的 LLM）：
 * 驗證 log 摘要，以及 A/B → 合併 → Stage 2 修復 → 存檔的完整流程。
 */
class KarateFlowTest {

    private static HttpServer server;
    private static String base;

    @BeforeAll
    static void startApi() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            int status = 404;
            String body = "{\"message\":\"not found\"}";
            String type = "application/json";
            Matcher pet = Pattern.compile("^/pets/([^/]+)$").matcher(path);
            if (pet.matches()) {
                String id = pet.group(1);
                boolean ok = id.matches("\\d+") && Integer.parseInt(id) >= 1 && Integer.parseInt(id) <= 100;
                status = ok ? 200 : 404;
                body = ok ? "{\"id\":" + id + ",\"name\":\"rex\"}" : "{\"message\":\"no such pet\"}";
            } else if (path.startsWith("/items/")) {            // 這個 API 什麼值都收
                status = 200;
                body = "{\"ok\":true}";
            } else if (path.equals("/health")) {
                status = 200;
                body = "{\"up\":true}";
            } else if (path.equals("/page")) {
                status = 500;
                body = "<!doctype html><html>" + "x".repeat(5000) + "</html>";
                type = "text/html";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", type);
            ex.sendResponseHeaders(status, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterAll
    static void stopApi() {
        server.stop(0);
    }

    private static KarateExecutor executor() {
        return new KarateExecutor(KarateExecutor.ExecutorConfig.realRun()
                .executeTimeoutSeconds(60).connectTimeoutMs(2000).readTimeoutMs(3000));
    }

    // ── log 摘要 ────────────────────────────────────────────────────────────

    @Test
    void digestClassifiesEveryKindOfFailure() {
        String feature = "Feature: digest\n\nBackground:\n  * url '" + base + "'\n\n"
                + "  Scenario Outline: wrong class\n    Given path '/pets/<id>'\n    When method get\n"
                + "    Then " + StatusSets.POSITIVE_MATCH + "\n    Examples:\n      | id |\n      | 500 |\n      | 600 |\n      | 700 |\n\n"
                + "  Scenario: body check\n    Given path '/pets/1'\n    When method get\n"
                + "    Then " + StatusSets.POSITIVE_MATCH + "\n    And match response.name == 'tom'\n\n"
                + "  Scenario: bare word\n    Given path '/pets/1'\n    And param status = available\n    When method get\n"
                + "    Then " + StatusSets.POSITIVE_MATCH + "\n\n"
                + "  Scenario: status step\n    Given path '/pets/999'\n    When method get\n    Then status 200\n\n"
                + "  Scenario: html page\n    Given path '/page'\n    When method get\n    Then " + StatusSets.POSITIVE_MATCH + "\n\n"
                + "  Scenario: refused\n    Given url 'http://127.0.0.1:1/x'\n    When method get\n    Then " + StatusSets.POSITIVE_MATCH + "\n\n"
                + "  Scenario: fine\n    Given path '/health'\n    When method get\n    Then " + StatusSets.POSITIVE_MATCH + "\n";

        KarateExecutor.ExecutionResult exec = executor().executeTest(feature, "digest", KarateExecutor.TestMode.EXECUTE);
        KarateLogDigest d = KarateLogDigest.from(exec);
        String text = d.toPromptText(100_000);
        System.out.println("──────── digest ────────\n" + text + "────────────────────────");

        assertEquals(9, d.total(), "Outline 3 列 + 6 個 Scenario");
        assertEquals(1, d.passed());

        KarateLogDigest.Group mismatch = group(d, "wrong class");
        assertEquals(KarateLogDigest.Category.STATUS_MISMATCH, mismatch.category);
        assertEquals(3, mismatch.count(), "同一原因的三列要合併成一組");
        assertEquals(3, mismatch.rows.size());
        assertEquals(404, mismatch.actualStatus);

        assertEquals(KarateLogDigest.Category.BODY_ASSERTION, group(d, "body check").category);

        KarateLogDigest.Group script = group(d, "bare word");
        assertEquals(KarateLogDigest.Category.SCRIPT_ERROR, script.category);
        assertTrue(script.hint.contains("available"), script.hint);

        KarateLogDigest.Group step = group(d, "status step");
        assertEquals(KarateLogDigest.Category.STATUS_MISMATCH, step.category);
        assertEquals(List.of(200), step.assertedStatus);

        assertEquals("(html 5028 bytes)", group(d, "html page").response);

        KarateLogDigest.Group refused = group(d, "refused");
        assertEquals(KarateLogDigest.Category.ENV_NETWORK, refused.category);
        assertFalse(refused.category.repairable);

        // 給 LLM 的文字：沒有堆疊、沒有暫存路徑、沒有 Karate 的標記、沒有色碼
        assertFalse(text.contains("\tat "), text);
        assertFalse(text.contains("com.intuit.karate."), text);
        assertFalse(text.contains("karate_test_"), text);
        assertFalse(text.contains(">>>>"), text);
        assertFalse(text.contains("\u001B["), text);
        assertTrue(d.toJson().contains("\"category\" : \"STATUS_MISMATCH\""));

        // 超過上限時也要先留下可修的
        String small = d.toPromptText(600);
        assertTrue(small.length() <= 620, small);
        assertTrue(small.contains("STATUS_MISMATCH"), small);
    }

    private static KarateLogDigest.Group group(KarateLogDigest d, String scenario) {
        return d.groups().stream().filter(g -> g.scenario.equals(scenario)).findFirst()
                .orElseThrow(() -> new AssertionError("找不到 " + scenario));
    }

    @Test
    void parseFailureIsReportedNotSwallowed() {
        String broken = "Feature: broken\n\n  Scenario: a\n    Given path '/a'\n    Examples:\n      | x |\n      | 1 |\n";
        KarateExecutor.ExecutionResult exec = executor().executeTest(broken, "broken", KarateExecutor.TestMode.EXECUTE);
        KarateLogDigest d = KarateLogDigest.from(exec);
        System.out.println("──────── parse failure ────────\n" + d.toPromptText(2000) + "\n───────────────");
        assertTrue(exec.getScenarioRecords().isEmpty());
        assertFalse(exec.isSyntaxValid(), exec.getSummary());
        assertEquals(KarateLogDigest.Category.PARSE_ERROR, d.groups().get(0).category);
        assertTrue(d.hasRepairable());
    }

    @Test
    void repairGuardRejectsTruncatedOutput() {
        String script = "Feature: t\n  Scenario: a\n  Scenario: b\n  Scenario: c\n  Scenario: d\n  Scenario: e\n";
        assertTrue(KarateGeneratorGPT.repairIsUsable(script, script));
        assertFalse(KarateGeneratorGPT.repairIsUsable(script, "Feature: t\n  Scenario: a\n"));
        assertFalse(KarateGeneratorGPT.repairIsUsable(script, "我無法修正"));
    }

    // ── 完整流程 ────────────────────────────────────────────────────────────

    /** A 線的 LLM 回傳骨架；修復的 LLM 把回應是 2xx 的那個 Outline 改成正向。 */
    private static final class FakeLlm implements ChatModel {
        final List<String> repairPrompts = new ArrayList<>();
        final String skeleton;

        FakeLlm(String skeleton) { this.skeleton = skeleton; }

        @Override
        public ChatResponse call(Prompt prompt) {
            String text = prompt.getContents();
            String answer;
            if (text.contains("修正專家")) {
                repairPrompts.add(text);
                Matcher m = Pattern.compile("```karate\\n(.*?)\\n```", Pattern.DOTALL).matcher(text);
                assertTrue(m.find());
                String script = m.group(1);
                int at = script.indexOf("Get item with invalid name");
                int line = script.indexOf(StatusSets.NEG_4XX_MATCH, at);
                answer = "修正如下：\n```karate\n" + script.substring(0, line) + StatusSets.POSITIVE_MATCH
                        + script.substring(line + StatusSets.NEG_4XX_MATCH.length()) + "\n```";
            } else {
                answer = skeleton;
            }
            return new ChatResponse(List.of(new Generation(new AssistantMessage(answer))));
        }
    }

    @Test
    void wholeFlowConvergesAndKeepsVerifiedAssertions() throws Exception {
        String swagger = """
                {"openapi":"3.0.0","info":{"title":"T","version":"1"},"servers":[{"url":"%s"}],"paths":{
                  "/pets/{id}":{"get":{"parameters":[{"name":"id","in":"path","required":true,
                        "schema":{"type":"integer","minimum":1,"maximum":100}}],"responses":{"200":{"description":"ok"}}}},
                  "/items/{name}":{"get":{"parameters":[{"name":"name","in":"path","required":true,
                        "schema":{"type":"string"}}],"responses":{"200":{"description":"ok"}}}},
                  "/health":{"get":{"responses":{"200":{"description":"ok"}}}}}}
                """.formatted(base);
        // 骨架故意有問題：有 Examples 卻寫成 Scenario:，/pets 只有正向 Outline，有一個不存在的端點
        String skeleton = """
                ```karate
                Feature: Flow Test

                Background:
                    * url '%s'

                  Scenario: Get pet with valid id
                    Given path '/pets/<id>'
                    When method get
                    Then %s
                    Examples:
                      | id |
                      | 1 |

                  Scenario Outline: Get item with invalid name
                    Given path '/items/<name>'
                    When method get
                    Then %s
                    Examples:
                      | name |
                      | zzz |

                  Scenario: Ghost endpoint valid
                    Given path '/ghost'
                    When method get
                    Then %s

                  Scenario: Health valid
                    Given path '/health'
                    When method get
                    Then %s
                ```
                """.formatted(base, StatusSets.POSITIVE_MATCH, StatusSets.NEG_4XX_MATCH,
                StatusSets.POSITIVE_MATCH, StatusSets.POSITIVE_MATCH);

        Set<Path> before = files(Paths.get("output", "karate"));
        Set<Path> logsBefore = files(Paths.get("output", "karate-logs"));
        logsBefore.addAll(files(Paths.get("output", "metrics")));
        FakeLlm llm = new FakeLlm(skeleton);
        KarateGeneratorGPT gen = new KarateGeneratorGPT();
        gen.chatModel = llm;     // agentChatModel 留 null：B 線用程式產生參數

        String saved;
        try {
            gen.execute("structural", List.of(new FileData("swagger.json", swagger)), null);
            Set<Path> created = files(Paths.get("output", "karate"));
            created.removeAll(before);
            assertEquals(1, created.size());
            saved = Files.readString(created.iterator().next());
            System.out.println("──────── saved feature ────────\n" + saved + "\n───────────────");
        } finally {
            // 測試產生的檔案不留在 output/
            Set<Path> created = files(Paths.get("output", "karate"));
            created.addAll(files(Paths.get("output", "karate-logs")));
            created.addAll(files(Paths.get("output", "metrics")));
            created.removeAll(before);
            created.removeAll(logsBefore);
            for (Path p : created) Files.deleteIfExists(p);
        }

        // 狀態碼不符程式就修得了，不用呼叫 LLM
        assertEquals(0, llm.repairPrompts.size(), "狀態碼不符應該由程式修");

        // 預期來自規則，不依實際回應改：API 沒有拒絕，要留著讓測試失敗
        assertAssertion(saved, "Get item with invalid name", StatusSets.NEG_4XX_MATCH);

        // B 線的值填進骨架，也補上骨架沒寫的負向 Outline
        assertTrue(saved.contains("| 100 |"), "邊界值要填進去\n" + saved);
        assertAssertion(saved, "GET /pets/{id} - NEG_4XX", StatusSets.NEG_4XX_MATCH);
        assertTrue(saved.contains("| 101 |"), saved);

        assertFalse(saved.contains("/ghost"), "不存在的端點要移除\n" + saved);
        assertTrue(saved.contains("/health"), "無參數端點要保留\n" + saved);
        assertTrue(saved.contains("Scenario Outline: Get pet with valid id"), "Scenario: 要升級成 Outline\n" + saved);

        // 存下來的腳本實際跑一次，失敗的只能是 API 沒有拒絕的列
        KarateExecutor.ExecutionResult rerun = executor().executeTest(saved, "rerun", KarateExecutor.TestMode.EXECUTE);
        TestFindings.onlyRejectionsTheApiDidNotMake(rerun);
        assertTrue(rerun.getScenariosPassed() >= 8, rerun.getSummary());
    }

    private static void assertAssertion(String feature, String scenario, String expected) {
        int at = feature.indexOf(scenario);
        assertTrue(at >= 0, scenario + " 不在腳本裡\n" + feature);
        int next = feature.indexOf("Scenario", at + scenario.length());
        String block = next < 0 ? feature.substring(at) : feature.substring(at, next);
        assertTrue(block.contains(expected), scenario + " 的斷言應該是 " + expected + "\n" + block);
    }

    private static Set<Path> files(Path dir) throws Exception {
        Set<Path> out = new HashSet<>();
        if (!Files.exists(dir)) return out;
        try (Stream<Path> s = Files.list(dir)) {
            s.forEach(out::add);
        }
        return out;
    }
}
