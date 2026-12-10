package micro.common;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;

/**
 * 呼叫另一個服務。連不上回 503、逾時回 504，由呼叫的一方決定其他狀態碼要怎麼處理。
 * 服務之間只用 HTTP，不共用記憶體，拆開部署也一樣能跑。
 */
public final class Downstream {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    /** 下游的回應：狀態碼和 JSON（沒有內容時是 null）。 */
    public record Reply(int status, JsonNode body) {
        public boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    private Downstream() {}

    public static Reply get(String service, String baseUrl, String path) {
        return send(service, HttpRequest.newBuilder(URI.create(baseUrl + path)).GET());
    }

    public static Reply delete(String service, String baseUrl, String path) {
        return send(service, HttpRequest.newBuilder(URI.create(baseUrl + path)).DELETE());
    }

    public static Reply post(String service, String baseUrl, String path, Object body) {
        try {
            return send(service, HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Reply send(String service, HttpRequest.Builder request) {
        try {
            HttpResponse<String> r = HTTP.send(request.timeout(TIMEOUT).header("Accept", "application/json").build(),
                    HttpResponse.BodyHandlers.ofString());
            JsonNode body = r.body() == null || r.body().isBlank() ? null : JSON.readTree(r.body());
            return new Reply(r.statusCode(), body);
        } catch (HttpConnectTimeoutException | ConnectException e) {
            throw ApiException.unavailable(service + "服務暫時無法使用");
        } catch (HttpTimeoutException e) {
            throw ApiException.gatewayTimeout(service + "服務沒有在時間內回應");
        } catch (IOException e) {
            throw ApiException.unavailable(service + "服務暫時無法使用");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ApiException.unavailable(service + "服務暫時無法使用");
        }
    }
}
