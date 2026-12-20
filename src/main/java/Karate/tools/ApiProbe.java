package Karate.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/**
 * 讓 Agent 試探真實 API，從回應看出 Swagger 沒寫的參數。試完要讓資料維持原樣：
 * DELETE 不試；PUT / PATCH 先記下原本的內容再改回來；POST 建立的資源會刪掉。
 */
public final class ApiProbe {

    private static final int MAX_BODY_CHARS = 500;
    private static final ObjectMapper JSON = new ObjectMapper();

    private ApiProbe() {}

    /** @return 給 Agent 看的結果；不能試的時候以 ERROR: 開頭 */
    public static String send(SwaggerSpec spec, SwaggerSpec.Endpoint ep, Map<String, String> pathValues,
                              Map<String, String> query, String body) {
        return Karate.micro.RequestGate.call(() -> sendNow(spec, ep, pathValues, query, body));
    }

    private static String sendNow(SwaggerSpec spec, SwaggerSpec.Endpoint ep, Map<String, String> pathValues,
                                  Map<String, String> query, String body) {
        if ("DELETE".equals(ep.method)) return "ERROR: DELETE 會刪掉資料，不能試探";
        String base = spec.serverUrl();
        if (base == null) return "ERROR: Swagger 沒有絕對的 server URL，無法呼叫真實 API";

        String path = ep.path;
        for (Map.Entry<String, String> e : pathValues.entrySet())
            path = path.replace("{" + e.getKey() + "}", encode(e.getValue()));
        if (path.contains("{")) return "ERROR: 路徑參數沒有給值：" + path;
        StringBuilder url = new StringBuilder(base).append(path);
        char separator = '?';
        for (Map.Entry<String, String> e : query.entrySet()) {
            url.append(separator).append(encode(e.getKey())).append('=').append(encode(e.getValue()));
            separator = '&';
        }

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        try {
            String target = url.toString();
            boolean changes = "PUT".equals(ep.method) || "PATCH".equals(ep.method);
            String before = null;
            if (changes) {
                HttpResponse<String> current = client.send(request(spec, base + path).GET().build(), HttpResponse.BodyHandlers.ofString());
                if (current.statusCode() < 200 || current.statusCode() >= 300)
                    return "ERROR: 讀不到資源原本的內容（" + current.statusCode() + "），試了無法還原";
                before = current.body();
            }

            HttpRequest.Builder b = request(spec, target);
            if (body != null) b.header("Content-Type", "application/json");
            b.method(ep.method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
            HttpResponse<String> resp = client.send(b.build(), HttpResponse.BodyHandlers.ofString());

            String note = "";
            boolean ok = resp.statusCode() >= 200 && resp.statusCode() < 300;
            if (ok && changes) note = restore(spec, client, base + path, ep.method, before);
            if (ok && "POST".equals(ep.method)) note = deleteCreated(spec, client, base, ep, resp.body());
            String text = resp.body() == null ? "" : resp.body();
            if (text.length() > MAX_BODY_CHARS) text = text.substring(0, MAX_BODY_CHARS) + "...";
            return "status=" + resp.statusCode() + " body=" + text + note;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "ERROR: 被中斷";
        } catch (Exception e) {
            return "ERROR: 無法呼叫真實 API: " + e.getClass().getSimpleName();
        }
    }

    /** GET 一個沒有路徑參數的端點，回傳完整內容；失敗是 null。 */
    public static String getBody(SwaggerSpec spec, String path) {
        return Karate.micro.RequestGate.call(() -> getBodyNow(spec, path));
    }

    private static String getBodyNow(SwaggerSpec spec, String path) {
        String base = spec.serverUrl();
        if (base == null) return null;
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            HttpResponse<String> resp = client.send(request(spec, base + path).GET().build(), HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() >= 200 && resp.statusCode() < 300 ? resp.body() : null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String restore(SwaggerSpec spec, HttpClient client, String url, String method, String before) throws Exception {
        HttpRequest.Builder b = request(spec, url).header("Content-Type", "application/json");
        b.method(method, HttpRequest.BodyPublishers.ofString(before));
        int status = client.send(b.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        return status < 300 ? "" : "（資料沒有還原：" + status + "）";
    }

    private static String deleteCreated(SwaggerSpec spec, HttpClient client, String base, SwaggerSpec.Endpoint post, String body) throws Exception {
        SwaggerSpec.Endpoint delete = StateCleanup.deleteFor(spec, post);
        if (delete == null) return "（這個 API 沒有對應的 DELETE，建立的資料留著）";
        JsonNode n = JSON.readTree(body);
        String field = StateCleanup.idField(delete);
        JsonNode id = n == null ? null : n.has(field) ? n.get(field) : n.get("id");
        if (id == null || !id.isValueNode()) return "（回應沒有 id，建立的資料留著）";
        String url = base + delete.path.replaceAll("\\{[^}]+}", encode(id.asText()));
        client.send(request(spec, url).DELETE().build(), HttpResponse.BodyHandlers.discarding());
        return "";
    }

    private static HttpRequest.Builder request(SwaggerSpec spec, String url) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10));
        ApiAuth.applyHeaders(spec, b);
        return b;
    }

    private static String encode(String v) {
        return URLEncoder.encode(v, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
