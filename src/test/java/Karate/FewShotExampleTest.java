package Karate;

import Fewshot.FewShotManager;
import Karate.tools.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Few-shot 範例會直接教 LLM 怎麼寫，所以它自己要能跑、要符合 prompt 的規則。 */
class FewShotExampleTest {

    @Test
    void examplesAreLoadedFromTheProjectFolder() {
        FewShotManager.LoadResult result = new FewShotManager().loadFewShotExamples();
        assertEquals(3, result.getFewShotFiles().size(), result.getMessages().toString());
    }

    @Test
    void exampleFollowsTheAssertionRules() throws Exception {
        String script = Files.readString(Paths.get("fewshot/example.feature"));
        assertFalse(script.matches("(?s).*\\bThen status\\b.*"), "禁止單一狀態碼");
        for (String line : script.split("\\R")) {
            String t = line.trim();
            if (t.startsWith("Then "))
                assertTrue(t.equals("Then " + StatusSets.POSITIVE_MATCH) || t.equals("Then " + StatusSets.NEG_4XX_MATCH), t);
        }
    }

    @Test
    void exampleCoversEveryEndpointOfItsSwagger() throws Exception {
        SwaggerSpec spec = SwaggerSpec.parse(Files.readString(Paths.get("fewshot/example_swagger.json")));
        String script = Files.readString(Paths.get("fewshot/example.feature"));
        var metrics = RunMetrics.analyzeScript(script, spec);
        assertEquals(List.of(), metrics.get("missingEndpoints"));
        assertEquals(metrics.get("paramsTotal"), metrics.get("paramsInScript"), metrics.toString());
    }

    /** 對照範例 Swagger 寫一個 API，範例腳本要全部通過。 */
    @Test
    void examplePassesAgainstAnApiThatFollowsItsSwagger() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/", x -> {
            String path = x.getRequestURI().getPath().substring(3);
            String query = x.getRequestURI().getQuery();
            String body = new String(x.getRequestBody().readAllBytes());
            int status;
            if (path.equals("/status")) {
                status = 200;
            } else if (path.equals("/records") && x.getRequestMethod().equals("GET")) {
                status = query.matches("limit=(100|[1-9][0-9]?)") ? 200 : 400;
            } else if (path.equals("/records")) {
                status = body.matches(".*\"title\":\"a{1,20}\".*|.*\"title\":\"abcdefghij\".*")
                        && body.matches(".*\"size\":(10|[0-9])[,}].*") ? 201 : 400;
                if (status == 201) {
                    byte[] reply = "{\"id\":7}".getBytes();
                    x.getResponseHeaders().add("Content-Type", "application/json");
                    x.sendResponseHeaders(201, reply.length);
                    x.getResponseBody().write(reply);
                    x.close();
                    return;
                }
            } else if (path.equals("/records/7")) {
                status = x.getRequestMethod().equals("DELETE") ? 204 : 200;
            } else {
                status = 404;
            }
            x.sendResponseHeaders(status, -1);
            x.close();
        });
        server.start();
        try {
            String script = Files.readString(Paths.get("fewshot/example.feature"))
                    .replace("http://localhost:9000", "http://127.0.0.1:" + server.getAddress().getPort());
            KarateExecutor.ExecutionResult run = new KarateExecutor(KarateExecutor.ExecutorConfig.realRun()
                    .executeTimeoutSeconds(60).connectTimeoutMs(2000).readTimeoutMs(3000))
                    .executeTest(script, "fewshot-example", KarateExecutor.TestMode.EXECUTE);
            assertEquals(0, run.getScenariosFailed(), KarateLogDigest.from(run).toPromptText(3000));
            assertTrue(run.getScenariosPassed() > 20, run.getSummary());
        } finally {
            server.stop(0);
        }
    }
}
