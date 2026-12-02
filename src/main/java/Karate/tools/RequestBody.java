package Karate.tools;

import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Map;

/**
 * 把一列參數組成真正要送出的 body。HTTP 驗證和寫進腳本都走這裡，所以兩邊送的內容一樣。
 *
 * 巢狀欄位的名稱是路徑：address.city、items[].sku。
 */
public final class RequestBody {

    private RequestBody() {}

    private static final ObjectMapper JSON = new ObjectMapper();

    /** @return 要送出的 body 文字；null 代表不送 body */
    public static String text(SwaggerSpec.Endpoint ep, Map<String, String> values) {
        String raw = values.get(SpecialValues.BODY);
        if (raw != null) return SpecialValues.MISSING.equals(raw) ? null : raw;
        ObjectNode tree = tree(ep, values);
        return tree == null ? null : tree.toString();
    }

    /** @return 這一列的 JSON 物件；這個端點沒有 body 欄位，或這一列沒有帶任何 body 欄位時是 null */
    public static ObjectNode tree(SwaggerSpec.Endpoint ep, Map<String, String> values) {
        ObjectNode root = JSON.createObjectNode();
        boolean any = false;
        for (ParamConstraint p : ParamRowValidator.rowParams(ep)) {
            if (!"body".equals(p.in) || !values.containsKey(p.name)) continue;
            any = true;
            String v = values.get(p.name);
            if (!SpecialValues.MISSING.equals(v)) put(root, p, v);
        }
        if (!any) return null;
        if (ep.body != null) padArrays(root, ep.body);
        return root;
    }

    /** 這一列放不進一般的 '<x>' 寫法，要用可以表達型別的欄位（欄位名稱加 !）。 */
    public static boolean needsTypedCells(SwaggerSpec.Endpoint ep, Map<String, String> values) {
        for (ParamConstraint p : ParamRowValidator.rowParams(ep)) {
            if (p.name.contains(".") || p.name.contains("[]")) return true;
            String v = values.get(p.name);
            if (v == null || "path".equals(p.in) || "header".equals(p.in)) continue;
            if (SpecialValues.isToken(v) || v.matches("(?s).*['\"<>|\\\\].*") || !v.equals(v.trim())) return true;
        }
        return values.containsKey(SpecialValues.BODY) || values.containsKey(SpecialValues.CONTENT_TYPE) || values.containsKey(SpecialValues.FIXTURE);
    }

    private static void put(ObjectNode root, ParamConstraint p, String value) {
        String[] parts = p.name.split("\\.");
        ObjectNode current = root;
        for (int i = 0; i < parts.length - 1; i++) {
            String part = parts[i];
            if (part.endsWith("[]")) {
                String field = part.substring(0, part.length() - 2);
                ArrayNode arr = current.withArray(field);
                if (arr.isEmpty()) arr.addObject();
                current = (ObjectNode) arr.get(0);
            } else {
                current = current.withObject(part);
            }
        }
        JsonNode node = typed(p, value);
        String leaf = parts[parts.length - 1];
        if (p.array && !SpecialValues.NULL.equals(value)) current.putArray(leaf).add(node);
        else current.set(leaf, node);
    }

    /** 型別對的值送數字或布林；故意型別錯的值（負向測試）送字串。 */
    private static JsonNode typed(ParamConstraint p, String value) {
        if (SpecialValues.NULL.equals(value)) return JSON.nullNode();
        if (SpecialValues.BLANK.equals(value)) return JSON.getNodeFactory().textNode(SpecialValues.BLANK_TEXT);
        if (("integer".equals(p.type) || "number".equals(p.type)) && value.matches("-?\\d+(\\.\\d+)?"))
            return JSON.getNodeFactory().numberNode(new java.math.BigDecimal(value));
        if ("boolean".equals(p.type) && value.matches("true|false"))
            return JSON.getNodeFactory().booleanNode(Boolean.parseBoolean(value));
        return JSON.getNodeFactory().textNode(value);
    }

    /** 陣列有 minItems 時，複製第一個元素補到下限，否則合法的列也會被 API 拒絕。 */
    private static void padArrays(ObjectNode node, SwaggerSpec.BodyField field) {
        for (SwaggerSpec.BodyField f : field.children) {
            JsonNode child = node.get(f.name);
            if (f.kind == SwaggerSpec.BodyField.Kind.OBJECT && child instanceof ObjectNode o) {
                padArrays(o, f);
            } else if (f.kind == SwaggerSpec.BodyField.Kind.ARRAY && child instanceof ArrayNode arr && !arr.isEmpty()) {
                if (arr.get(0) instanceof ObjectNode first) padArrays(first, f);
                if (f.minItems != null)
                    while (arr.size() < f.minItems) arr.add(arr.get(0).deepCopy());
            }
        }
    }
}
