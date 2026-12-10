package Karate.micro;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 單獨測一個服務時，它參照的資料（例如選課服務的 studentId、courseId）存在別的服務，
 * 自己的 Swagger 沒有列表可以取真實的值。依服務相依圖（SDG）的參照邊，
 * 到被參照的服務的列表（例如學生服務的 GET /api/students）取現在真的存在的值。
 *
 * <p>取到的值給兩個地方用：
 * <ul>
 *   <li>A 線、B 線的 LLM：放進自訂 prompt（{@link #prompt}）</li>
 *   <li>B 線送真實請求驗證時的真實值（{@code ParamHttpVerifier} 讀 {@link #current()}）</li>
 * </ul>
 * 只有微服務測試會設定；單一服務的流程沒有設定，行為不變。
 */
public final class RelatedValues {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_VALUES = 10;

    /** 一個參照：這個參數的真實值可以到 url（被參照的服務的列表）取。 */
    public record Source(String param, String service, String url, List<String> values) {}

    /** 目前在產生的測試對象可以用的參照（一次只跑一個微服務工作，見決定 L8）。 */
    private static volatile List<Source> current = List.of();

    private RelatedValues() {}

    public static List<Source> current() {
        return current;
    }

    public static void set(List<Source> sources) {
        current = sources == null ? List.of() : List.copyOf(sources);
    }

    public static void clear() {
        current = List.of();
    }

    /**
     * 這個服務參照的資料，各到哪裡取。
     * @param serviceUrls 服務名稱 → 這個服務自己的網址（不是 gateway）
     * @param fetch       GET 一個網址，回傳 2xx 的內容，失敗回傳 null
     */
    public static List<Source> sources(ServiceDependencyGraph graph, String service, Map<String, String> serviceUrls,
                                       Function<String, String> fetch) {
        List<Source> out = new ArrayList<>();
        if (graph == null) return out;
        Set<String> seen = new LinkedHashSet<>();
        for (ServiceDependencyGraph.Edge e : graph.edges()) {
            if (!service.equals(e.from()) || e.param() == null || e.to() == null || e.resource() == null) continue;
            String base = serviceUrls.get(e.to());
            if (base == null || !seen.add(e.param() + "|" + e.to())) continue;
            String url = base.replaceAll("/+$", "") + collection(e.resource());
            String body = fetch.apply(url);
            List<String> values = body == null ? List.of() : values(body, e.param());
            if (!values.isEmpty()) out.add(new Source(e.param(), e.to(), url, values));
        }
        return out;
    }

    /** /api/students/{studentId} 的列表是 /api/students。 */
    static String collection(String resource) {
        return resource.replaceAll("/\\{[^/}]+}$", "");
    }

    /** 列表回應裡這個參數的值：同名欄位，沒有時用 id。 */
    public static List<String> values(String body, String param) {
        Map<String, Set<String>> byKey = new LinkedHashMap<>();
        try {
            walk(JSON.readTree(body), null, byKey);
        } catch (Exception e) {
            return List.of();
        }
        Set<String> v = byKey.getOrDefault(fuzzy(param), byKey.getOrDefault("id", Set.of()));
        return new ArrayList<>(v);
    }

    private static void walk(JsonNode n, String key, Map<String, Set<String>> out) {
        if (n == null || n.isNull()) return;
        if (n.isValueNode()) {
            if (key != null) {
                Set<String> s = out.computeIfAbsent(key, k -> new LinkedHashSet<>());
                if (s.size() < MAX_VALUES) s.add(n.asText());
            }
        } else if (n.isArray()) {
            for (JsonNode c : n) walk(c, key, out);
        } else {
            Iterator<Map.Entry<String, JsonNode>> it = n.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                walk(e.getValue(), fuzzy(e.getKey()), out);
            }
        }
    }

    static String fuzzy(String name) {
        return name == null ? "" : name.toLowerCase().replaceAll("[^a-z0-9]", "");
    }

    /** 給 LLM 的說明（自訂 prompt）；沒有參照時是空字串。 */
    public static String prompt(List<Source> sources) {
        if (sources.isEmpty()) return "";
        StringBuilder s = new StringBuilder("[Real values from related services]\n"
                + "This service only stores references to data owned by other services. "
                + "These values exist right now; values not listed do not exist and will be rejected:\n");
        for (Source x : sources)
            s.append("- ").append(x.param()).append(" (owned by ").append(x.service()).append(", GET ").append(x.url())
                    .append("): ").append(String.join(", ", x.values())).append('\n');
        s.append("Use these values for POSITIVE rows. Use a value that is not listed only for rows that expect the reference to be missing.\n");
        return s.toString();
    }

    /** 實際用的 GET。 */
    public static String get(String url) {
        try {
            HttpResponse<String> r = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build().send(
                    HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(8)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            return r.statusCode() >= 200 && r.statusCode() < 300 ? r.body() : null;
        } catch (Exception e) {
            return null;
        }
    }
}
