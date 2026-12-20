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

import static org.junit.jupiter.api.Assertions.*;

/**
 * 基準列的成功回應是快取給的（有 Age 標頭）、而且帶了查詢參數：快取常常不看查詢參數，
 * 這個 2xx 不能證明參數被接受。這種端點的基準列算沒確認，MBCC 的其他基準列也不用快取的回應確認。
 */
class BaseCacheTest {

    private HttpServer server;
    private String base;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    /** /cached 每個 2xx 都帶 Age（像 CDN）；/fresh 不帶。page 只收 1～10。 */
    private void handle(HttpExchange x) throws IOException {
        String q = x.getRequestURI().getRawQuery();
        String page = q == null || !q.contains("page=") ? "" : q.replaceAll(".*page=([^&]*).*", "$1");
        boolean ok = page.matches("\\d+") && Integer.parseInt(page) >= 1 && Integer.parseInt(page) <= 10;
        if (ok && x.getRequestURI().getPath().startsWith("/cached")) x.getResponseHeaders().add("Age", "42");
        byte[] b = (ok ? "[]" : "{\"error\":\"page\"}").getBytes(StandardCharsets.UTF_8);
        x.sendResponseHeaders(ok ? 200 : 400, b.length);
        x.getResponseBody().write(b);
        x.close();
    }

    @Test
    void cachedSuccessWithQueryParamsDoesNotConfirmTheBase() {
        String swagger = """
                {"openapi":"3.0.0","servers":[{"url":"%s"}],"paths":{
                  "/cached":{"get":{"parameters":[{"name":"page","in":"query","required":true,"schema":{"type":"integer","minimum":1,"maximum":10}}],
                    "responses":{"200":{"description":"ok"},"400":{"description":"bad"}}}},
                  "/fresh":{"get":{"parameters":[{"name":"page","in":"query","required":true,"schema":{"type":"integer","minimum":1,"maximum":10}}],
                    "responses":{"200":{"description":"ok"},"400":{"description":"bad"}}}}}}
                """.formatted(base);
        SwaggerSpec spec = SwaggerSpec.parse(swagger);
        ParamTable table = new ParamAgent(null).generate(swagger, new SwaggerConstraintAnalyzer().decideStrategies(swagger), "", "", null);
        ParamHttpVerifier v = new ParamHttpVerifier(spec, base);
        v.setCombination(Combinations.Mode.MBCC);
        v.setMbccBases(2);
        ParamHttpVerifier.Report r = v.verify(table);

        assertTrue(r.cachedBases.contains("GET /cached"), "快取給的成功回應不算確認：" + r.unresolved);
        assertFalse(r.cachedBases.contains("GET /fresh"), r.unresolved.toString());
        assertEquals(1, r.allBases.get("GET /cached").size(), "第二組基準列不能用快取的回應確認");
        assertEquals(2, r.allBases.get("GET /fresh").size(), "沒有快取時 MBCC 有兩組基準列");
        assertEquals(r.bases.get("GET /fresh"), r.allBases.get("GET /fresh").get(0), "第一組就是 bases 裡的那個");
    }
}
