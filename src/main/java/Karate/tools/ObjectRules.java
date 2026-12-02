package Karate.tools;

import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 物件規則：測 body 的「形狀」，不是單一欄位的值（單一欄位的值由 ParamCandidateFinder 處理）。
 * 包含最小 / 最大物件、{}、null、多出屬性、巢狀物件和陣列的邊界。
 *
 * 不確定 API 會不會接受的情況（例如 Swagger 沒寫 additionalProperties 時多一個屬性）列為 POSITIVE，
 * 被拒絕時 ParamHttpVerifier 會依實際回應改成負向。
 */
public final class ObjectRules {

    private ObjectRules() {}

    public record Row(String cls, Map<String, String> values, String why) {}

    /** 超過這個 maxItems 就不產生邊界列（太大的陣列放進 Examples 沒有意義）。 */
    private static final int MAX_ARRAY_BOUNDARY = 50;
    private static final ObjectMapper JSON = new ObjectMapper();

    public static List<Row> rows(SwaggerSpec.Endpoint ep) {
        if (ep.body == null || ep.body.children.isEmpty()) return List.of();

        Map<String, String> typical = new LinkedHashMap<>();
        Map<String, String> minimal = new LinkedHashMap<>();
        for (ParamConstraint p : ParamRowValidator.rowParams(ep)) {
            if (!"body".equals(p.in)) continue;
            String v = ParamCandidateFinder.typical(p);
            if (v == null) return List.of();    // 組不出合法的物件，形狀的測試就沒有意義
            typical.put(p.name, v);
            minimal.put(p.name, p.required ? v : SpecialValues.MISSING);
        }
        if (typical.isEmpty()) return List.of();

        List<Row> out = new ArrayList<>();
        ObjectNode good = RequestBody.tree(ep, typical);
        boolean hasRequired = ep.body.children.stream().anyMatch(f -> f.required);

        out.add(new Row(TestRow.POSITIVE, typical, "最大物件（含全部選填）"));
        out.add(new Row(TestRow.POSITIVE, minimal, "最小物件（只有必填）"));
        out.add(body(hasRequired ? TestRow.NEG_4XX : TestRow.POSITIVE, "{}", "物件: 空物件"));
        out.add(body(TestRow.NEG_4XX, "null", "物件: body 是 null"));
        out.add(body(TestRow.NEG_4XX, "\"text\"", "物件: body 是字串"));

        addExtraProperties(out, ep.body, good, good, "物件");
        walk(out, ep.body, good, good, "");
        return out;
    }

    private static void walk(List<Row> out, SwaggerSpec.BodyField parent, ObjectNode current, ObjectNode root, String label) {
        for (SwaggerSpec.BodyField f : parent.children) {
            JsonNode saved = current.get(f.name);
            if (saved == null) continue;
            String name = label + f.name;

            if (f.kind == SwaggerSpec.BodyField.Kind.OBJECT) {
                boolean hasRequired = f.children.stream().anyMatch(c -> c.required);
                addVariant(out, current, root, f.name, JSON.createObjectNode(), hasRequired ? TestRow.NEG_4XX : TestRow.POSITIVE, name + ": 空物件");
                addVariant(out, current, root, f.name, JSON.getNodeFactory().textNode("text"), TestRow.NEG_4XX, name + ": 物件換成字串");
                if (saved instanceof ObjectNode inner) {
                    addExtraProperties(out, f, inner, root, name);
                    walk(out, f, inner, root, name + ".");
                }
            } else if (f.kind == SwaggerSpec.BodyField.Kind.ARRAY && saved instanceof ArrayNode arr && !arr.isEmpty()) {
                JsonNode element = arr.get(0);
                boolean mustHaveItems = f.minItems != null && f.minItems > 0;
                addVariant(out, current, root, f.name, JSON.createArrayNode(), mustHaveItems ? TestRow.NEG_4XX : TestRow.POSITIVE, name + ": 空陣列");
                addVariant(out, current, root, f.name, JSON.getNodeFactory().textNode("text"), TestRow.NEG_4XX, name + ": 不是陣列");
                if (f.minItems != null && f.minItems > 1)
                    addVariant(out, current, root, f.name, repeat(element, f.minItems - 1), TestRow.NEG_4XX, name + ": 少於 minItems");
                if (f.maxItems != null && f.maxItems <= MAX_ARRAY_BOUNDARY) {
                    addVariant(out, current, root, f.name, repeat(element, f.maxItems), TestRow.POSITIVE, name + ": 等於 maxItems");
                    addVariant(out, current, root, f.name, repeat(element, f.maxItems + 1), TestRow.NEG_4XX, name + ": 多於 maxItems");
                }
                if (element instanceof ObjectNode inner) walk(out, f, inner, root, name + "[].");
            }
        }
    }

    private static void addExtraProperties(List<Row> out, SwaggerSpec.BodyField field, ObjectNode current, ObjectNode root, String label) {
        String cls = field.closed ? TestRow.NEG_4XX : TestRow.POSITIVE;
        current.put("undefinedField", "x");
        out.add(body(cls, root.toString(), label + ": 多一個未定義屬性"));
        current.remove("undefinedField");
    }

    /** 暫時換掉 current 的一個欄位，記下整個 body 後換回來。 */
    private static void addVariant(List<Row> out, ObjectNode current, ObjectNode root, String field, JsonNode value, String cls, String why) {
        JsonNode saved = current.get(field);
        current.set(field, value);
        out.add(body(cls, root.toString(), why));
        current.set(field, saved);
    }

    private static ArrayNode repeat(JsonNode element, int times) {
        ArrayNode arr = JSON.createArrayNode();
        for (int i = 0; i < times; i++) arr.add(element.deepCopy());
        return arr;
    }

    private static Row body(String cls, String body, String why) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put(SpecialValues.BODY, body);
        return new Row(cls, values, why);
    }
}
