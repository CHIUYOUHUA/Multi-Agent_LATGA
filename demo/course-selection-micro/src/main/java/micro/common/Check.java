package micro.common;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.Set;
import java.util.regex.Pattern;

/** 手動驗證請求內容，規則和 openapi.json 一致。 */
public final class Check {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern DATE_SHAPE = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final DateTimeFormatter STRICT_DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT);
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final Pattern UUID = Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    private Check() {}

    public static JsonNode object(String body) {
        JsonNode node;
        try {
            node = body == null || body.isBlank() ? null : JSON.readTree(body);
        } catch (Exception e) {
            throw ApiException.badRequest("JSON 格式錯誤");
        }
        if (node == null || !node.isObject()) throw ApiException.badRequest("body 必須是 JSON 物件");
        return node;
    }

    /** additionalProperties: false */
    public static void onlyFields(JsonNode object, String where, Set<String> allowed) {
        object.fieldNames().forEachRemaining(name -> {
            if (!allowed.contains(name)) throw ApiException.badRequest(where + " 不能有未定義的屬性 " + name);
        });
    }

    public static int id(String raw, String name) {
        try {
            int id = Integer.parseInt(raw);
            if (id >= 1) return id;
        } catch (NumberFormatException ignored) {
            // 下面統一回錯誤
        }
        throw ApiException.badRequest(name + " 必須是正整數");
    }

    public static String matches(String raw, String name, Pattern pattern) {
        if (raw == null || !pattern.matcher(raw).matches()) throw ApiException.badRequest(name + " 格式不正確");
        return raw;
    }

    // ── 查詢參數 ──

    public static Integer queryInt(String raw, String name, int min, int max) {
        if (raw == null) return null;
        try {
            int v = Integer.parseInt(raw);
            if (v >= min && v <= max) return v;
        } catch (NumberFormatException ignored) {
            // 下面統一回錯誤
        }
        throw ApiException.badRequest(name + " 必須是 " + min + " 到 " + max + " 的整數");
    }

    public static String queryEnum(String raw, String name, Set<String> allowed) {
        if (raw == null) return null;
        if (!allowed.contains(raw)) throw ApiException.badRequest(name + " 只能是 " + allowed);
        return raw;
    }

    public static String queryText(String raw, String name, int max) {
        if (raw == null) return null;
        if (raw.length() > max) throw ApiException.badRequest(name + " 最長 " + max + " 個字");
        return raw;
    }

    // ── header ──

    public static String uuidHeader(String raw, String name) {
        if (raw == null || raw.isBlank()) throw ApiException.badRequest(name + " 是必填的 header");
        if (!UUID.matcher(raw).matches()) throw ApiException.badRequest(name + " 必須是 UUID");
        return raw;
    }

    // ── body 欄位 ──

    public static JsonNode field(JsonNode parent, String field, boolean required) {
        JsonNode v = parent.get(field);
        if (v == null && required) throw ApiException.badRequest(field + " 是必填");
        return v;
    }

    public static String text(JsonNode parent, String field, boolean required, int min, int max) {
        JsonNode v = field(parent, field, required);
        if (v == null) return null;
        if (!v.isTextual()) throw ApiException.badRequest(field + " 必須是字串");
        String s = v.asText();
        if (s.isBlank() && min > 0) throw ApiException.badRequest(field + " 不能是空白");
        if (s.length() < min || s.length() > max)
            throw ApiException.badRequest(field + " 長度必須是 " + min + " 到 " + max);
        return s;
    }

    public static String pattern(JsonNode parent, String field, boolean required, Pattern pattern) {
        JsonNode v = field(parent, field, required);
        if (v == null) return null;
        if (!v.isTextual()) throw ApiException.badRequest(field + " 必須是字串");
        if (!pattern.matcher(v.asText()).matches()) throw ApiException.badRequest(field + " 格式不正確");
        return v.asText();
    }

    public static String email(JsonNode parent, String field, boolean required) {
        String s = text(parent, field, required, 3, 100);
        if (s != null && !EMAIL.matcher(s).matches()) throw ApiException.badRequest(field + " 不是正確的 email");
        return s;
    }

    public static Integer integer(JsonNode parent, String field, boolean required, int min, int max) {
        JsonNode v = field(parent, field, required);
        if (v == null) return null;
        if (!v.isIntegralNumber() || !v.canConvertToInt()) throw ApiException.badRequest(field + " 必須是整數");
        int n = v.asInt();
        if (n < min || n > max) throw ApiException.badRequest(field + " 必須是 " + min + " 到 " + max);
        return n;
    }

    public static Double number(JsonNode parent, String field, boolean required, double min, double max) {
        JsonNode v = field(parent, field, required);
        if (v == null) return null;
        if (!v.isNumber()) throw ApiException.badRequest(field + " 必須是數字");
        double n = v.asDouble();
        if (n < min || n > max) throw ApiException.badRequest(field + " 必須是 " + min + " 到 " + max);
        return n;
    }

    public static String oneOf(JsonNode parent, String field, boolean required, Set<String> allowed) {
        JsonNode v = field(parent, field, required);
        if (v == null) return null;
        if (!v.isTextual() || !allowed.contains(v.asText())) throw ApiException.badRequest(field + " 只能是 " + allowed);
        return v.asText();
    }

    public static LocalDate date(JsonNode parent, String field, boolean required) {
        JsonNode v = field(parent, field, required);
        if (v == null) return null;
        if (!v.isTextual() || !DATE_SHAPE.matcher(v.asText()).matches())
            throw ApiException.badRequest(field + " 必須是 YYYY-MM-DD 格式的日期");
        try {
            return LocalDate.parse(v.asText(), STRICT_DATE);
        } catch (DateTimeParseException e) {
            throw ApiException.badRequest(field + " 不是存在的日期");
        }
    }

    public static JsonNode object(JsonNode parent, String field, boolean required) {
        JsonNode v = field(parent, field, required);
        if (v == null) return null;
        if (!v.isObject()) throw ApiException.badRequest(field + " 必須是物件");
        return v;
    }

    public static JsonNode array(JsonNode parent, String field, boolean required, int minItems, int maxItems) {
        JsonNode v = field(parent, field, required);
        if (v == null) return null;
        if (!v.isArray()) throw ApiException.badRequest(field + " 必須是陣列");
        if (v.size() < minItems || v.size() > maxItems)
            throw ApiException.badRequest(field + " 必須有 " + minItems + " 到 " + maxItems + " 個元素");
        return v;
    }
}
