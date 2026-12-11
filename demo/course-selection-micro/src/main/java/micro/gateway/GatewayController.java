package micro.gateway;

import jakarta.servlet.http.HttpServletRequest;
import micro.common.Services;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 轉送規則（由上往下比對）：
 * /api/courses/{courseId}/enrollments/** → 選課服務；/api/courses/** → 課程服務；/api/students/** → 學生服務。
 * 轉送 method、query、body 和 Content-Type、Accept、X-Request-Id 三個 header；/internal/** 不轉送。
 * 下游連不上回 503、逾時回 504，下游自己的狀態碼原樣轉給使用者。
 */
@RestController
public class GatewayController {

    private static final Pattern ENROLLMENTS = Pattern.compile("^/api/courses/[^/]+/enrollments(/.*)?$");
    private static final Pattern COURSES = Pattern.compile("^/api/courses(/.*)?$");
    private static final Pattern STUDENTS = Pattern.compile("^/api/students(/.*)?$");
    private static final List<String> FORWARDED_HEADERS = List.of("Content-Type", "Accept", "X-Request-Id");
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final Services services;

    public GatewayController(Services services) {
        this.services = services;
    }

    /** gateway 的 health：每個服務都正常才是 UP。 */
    @GetMapping("/api/health")
    public ResponseEntity<Map<String, Object>> health() {
        Map<String, Object> each = new LinkedHashMap<>();
        boolean up = true;
        for (Map.Entry<String, String> s : Map.of("students", services.students, "courses", services.courses,
                "enrollments", services.enrollments).entrySet()) {
            String state;
            try {
                HttpResponse<Void> r = HTTP.send(HttpRequest.newBuilder(URI.create(s.getValue() + "/api/health"))
                        .timeout(Duration.ofSeconds(2)).GET().build(), HttpResponse.BodyHandlers.discarding());
                state = r.statusCode() == 200 ? "UP" : "DOWN";
            } catch (IOException e) {
                state = "DOWN";
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                state = "DOWN";
            }
            each.put(s.getKey(), state);
            up &= "UP".equals(state);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", up ? "UP" : "DOWN");
        body.put("services", new java.util.TreeMap<>(each));
        return ResponseEntity.status(up ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE).body(body);
    }

    @RequestMapping("/api/**")
    public ResponseEntity<byte[]> forward(HttpServletRequest request) throws IOException {
        String path = request.getRequestURI();
        String target = route(path);
        if (target == null) return error(HttpStatus.NOT_FOUND, "找不到這個路徑");

        String query = request.getQueryString();
        HttpRequest.Builder out = HttpRequest.newBuilder(URI.create(target + path + (query == null ? "" : "?" + query)))
                .timeout(TIMEOUT);
        for (String h : FORWARDED_HEADERS) {
            String v = request.getHeader(h);
            if (v != null) out.header(h, v);
        }
        byte[] body = request.getInputStream().readAllBytes();
        out.method(request.getMethod(), body.length == 0 ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));

        HttpResponse<byte[]> r;
        try {
            r = HTTP.send(out.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (HttpConnectTimeoutException | ConnectException e) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "服務暫時無法使用");
        } catch (HttpTimeoutException e) {
            return error(HttpStatus.GATEWAY_TIMEOUT, "服務沒有在時間內回應");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return error(HttpStatus.SERVICE_UNAVAILABLE, "服務暫時無法使用");
        }
        HttpHeaders headers = new HttpHeaders();
        r.headers().firstValue("Content-Type").ifPresent(v -> headers.set("Content-Type", v));
        return new ResponseEntity<>(r.body(), headers, r.statusCode());
    }

    private String route(String path) {
        if (ENROLLMENTS.matcher(path).matches()) return services.enrollments;
        if (COURSES.matcher(path).matches()) return services.courses;
        if (STUDENTS.matcher(path).matches()) return services.students;
        return null;
    }

    private static ResponseEntity<byte[]> error(HttpStatus status, String message) {
        String json = "{\"error\":\"" + message + "\"}";
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .body(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
}
