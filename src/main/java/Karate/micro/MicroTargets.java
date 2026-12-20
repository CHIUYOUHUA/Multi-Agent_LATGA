package Karate.micro;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 微服務的輸入：一份 gateway 的 Swagger（可以沒有）、每個服務各一份 Swagger、一份整個系統的 ODG（可以沒有）。
 * 依「從哪裡測」的設定（gateway、services、both）決定要產生哪幾份測試，每一份就是一個一般的 LATGA 輸入
 * （一份 Swagger＋只留這份 Swagger 操作的 ODG），所以原本單一服務的流程完全不用改。
 *
 * <p>從 gateway 測：看到的是使用者看到的結果；直接測每個服務：錯誤分得清楚是哪個服務。
 * 兩邊都測時，同一個規則在 gateway 失敗、在服務通過，就是 gateway 的問題（錯誤定位，見 {@link Localization}）。
 */
public final class MicroTargets {

    private static final ObjectMapper JSON = new ObjectMapper();
    public static final String GATEWAY = "gateway";

    /** 從哪裡測 */
    public enum Where { GATEWAY, SERVICES, BOTH;
        public static Where parse(String s) {
            if (s == null || s.isBlank()) return BOTH;
            return switch (s.trim().toLowerCase(Locale.ROOT)) {
                case "gateway" -> GATEWAY;
                case "services", "service" -> SERVICES;
                case "both" -> BOTH;
                default -> throw new IllegalArgumentException("target 只能是 gateway、services、both：" + s);
            };
        }
    }

    /** 一份要產生的測試：名稱（gateway 或服務名稱）、Swagger、這份 Swagger 用到的 ODG。 */
    public record Target(String name, String swaggerFileName, String swagger, String odg, Set<String> operations, String serverUrl) {}

    private MicroTargets() {}

    /**
     * @param gateway  gateway 的 Swagger（檔名、內容），可以是 null
     * @param services 每個服務的 Swagger（檔名 → 內容）
     * @param odg      整個系統的 ODG，可以是 null
     */
    public static List<Target> plan(Map.Entry<String, String> gateway, Map<String, String> services, String odg, Where where) {
        List<Target> out = new ArrayList<>();
        if (where != Where.SERVICES) {
            if (gateway == null) throw new IllegalArgumentException("要從 gateway 測，但沒有 gateway 的 Swagger");
            out.add(target(GATEWAY, gateway.getKey(), gateway.getValue(), odg));
        }
        if (where != Where.GATEWAY) {
            if (services.isEmpty()) throw new IllegalArgumentException("要直接測每個服務，但沒有服務的 Swagger");
            Set<String> names = new HashSet<>();
            for (Map.Entry<String, String> s : services.entrySet()) {
                String name = serviceName(s.getKey());
                if (!names.add(name)) throw new IllegalArgumentException("服務名稱重複：" + name);
                out.add(target(name, s.getKey(), s.getValue(), odg));
            }
        }
        return out;
    }

    public static Target target(String name, String fileName, String swagger, String odg) {
        Set<String> ops = operations(swagger);
        if (ops.isEmpty()) throw new IllegalArgumentException(fileName + " 沒有任何操作，不是 Swagger？");
        return new Target(name, fileName, swagger, odg == null ? null : filterOdg(odg, ops), ops, serverUrl(swagger));
    }

    /** 服務名稱取檔名：students.json → students、openapi-courses.yaml → courses。 */
    public static String serviceName(String fileName) {
        String n = fileName.replaceAll("^.*[\\\\/]", "").replaceAll("\\.(json|ya?ml)$", "");
        n = n.replaceAll("(?i)^(openapi|swagger)[-_.]?", "").replaceAll("(?i)[-_.]?(openapi|swagger)$", "");
        n = n.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        return n.isEmpty() ? "service" : n;
    }

    /** Swagger 裡全部的操作，格式和 ODG 的 label 一樣：「GET /api/students」。 */
    public static Set<String> operations(String swagger) {
        Set<String> out = new java.util.LinkedHashSet<>();
        JsonNode paths = read(swagger).path("paths");
        paths.fieldNames().forEachRemaining(p -> paths.get(p).fieldNames().forEachRemaining(m -> {
            if (Set.of("get", "post", "put", "delete", "patch", "head", "options").contains(m))
                out.add(m.toUpperCase(Locale.ROOT) + " " + p);
        }));
        return out;
    }

    public static String serverUrl(String swagger) {
        JsonNode s = read(swagger).path("servers");
        return s.isArray() && !s.isEmpty() ? s.get(0).path("url").asText("").replaceAll("/+$", "") : "";
    }

    /** ODG 只留這份 Swagger 有的操作，兩端都留下來的邊才留。 */
    public static String filterOdg(String odg, Set<String> operations) {
        JsonNode root = read(odg);
        ObjectNode out = JSON.createObjectNode();
        ArrayNode nodes = out.putArray("nodes");
        ArrayNode edges = out.putArray("edges");
        Set<Integer> kept = new HashSet<>();
        for (JsonNode n : root.path("nodes")) {
            if (operations.contains(n.path("label").asText())) {
                nodes.add(n);
                kept.add(n.path("id").asInt());
            }
        }
        for (JsonNode e : root.path("edges"))
            if (kept.contains(e.path("from").asInt()) && kept.contains(e.path("to").asInt())) edges.add(e);
        try {
            return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(out);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 每個服務負責哪些操作，給 SDG 和錯誤定位用。 */
    public static Map<String, Set<String>> owners(List<Target> targets) {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        for (Target t : targets) if (!GATEWAY.equals(t.name())) out.put(t.name(), t.operations());
        return out;
    }

    public static JsonNode read(String json) {
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException("不是 JSON：" + e.getMessage());
        }
    }
}
