package Karate.tools;

import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 產生放得下特殊值的 Scenario Outline。一般寫法 param q = '&lt;q&gt;' 是把值代入文字，放不進 null、純空白、
 * 引號和物件；Examples 欄位名稱加 ! 時，Karate 會把儲存格當成 JSON / JS 運算式，什麼值都能原樣送出：
 *
 *   And param q_name = q_name       →  | q_name!     | reqBody!           |
 *   And request reqBody                | "' OR 1=1"  | {"age":null}       |
 *
 * 查詢參數的欄位加 q_ 開頭，避免名稱和 Karate 的關鍵字或含 - 的參數名稱衝突。
 */
public final class TypedOutline {

    private TypedOutline() {}

    private static final String BODY_COLUMN = "reqBody";
    private static final String CONTENT_TYPE_COLUMN = "contentType";
    private static final String FIXTURE_COLUMN = "fixtureBody";
    private static final String QUERY_PREFIX = "q_";
    private static final String JSON_CONTENT_TYPE = "application/json";
    private static final ObjectMapper JSON = new ObjectMapper();

    static List<String> build(SwaggerSpec spec, SwaggerSpec.Endpoint ep, String cls, List<TestRow> rows) {
        SwaggerSpec.Endpoint post = "DELETE".equals(ep.method) ? StateCleanup.postFor(spec, ep) : null;
        List<TestRow> fixtures = new ArrayList<>(), others = new ArrayList<>();
        for (TestRow r : rows) (post != null && r.values().containsKey(SpecialValues.FIXTURE) ? fixtures : others).add(r);
        if (fixtures.isEmpty()) return build(ep, null, cls, others);
        List<String> out = build(ep, post, cls, fixtures);
        if (!others.isEmpty()) {
            out.add("");
            out.addAll(build(ep, null, cls, others));
        }
        return out;
    }

    /** @param fixturePost 不是 null 時，這些列先建立資源，再對剛建立的那一筆送這個請求 */
    private static List<String> build(SwaggerSpec.Endpoint ep, SwaggerSpec.Endpoint fixturePost, String cls, List<TestRow> rows) {
        List<ParamConstraint> params = ParamRowValidator.rowParams(ep);
        String idField = fixturePost == null ? null : StateCleanup.idField(ep);
        boolean hasBody = rows.stream().anyMatch(r -> r.values().containsKey(SpecialValues.BODY))
                || params.stream().anyMatch(p -> "body".equals(p.in));
        boolean setsContentType = rows.stream().anyMatch(r -> contentType(r.values()) != null);

        List<String> out = new ArrayList<>();
        if (TestRow.NEG_ACCEPTED.equals(cls)) out.add("  # API_SUSPECT: 這些值違反規則，但 API 實際回 2xx");
        out.add("  Scenario Outline: " + ep.key + " - " + cls + (fixturePost == null ? " - 特殊值" : " - 先建立再刪除"));
        if (fixturePost == null) {
            out.add("    Given path '" + ep.path.replaceAll("\\{([^}]+)}", "<$1>") + "'");
        } else {
            String collection = fixturePost.path.replaceAll("\\{([^}]+)}", "<$1>").replaceAll("/+$", "");
            out.add("    Given path '" + collection + "'");
            out.add("    And request " + FIXTURE_COLUMN);
            out.add("    When method post");
            out.add("    Then " + StatusSets.POSITIVE_MATCH);
            out.add("    * def fixtureId = response['" + idField + "'] || response.id");
            // 清理時用：DELETE 沒有成功，afterScenario 要把這一筆刪掉，下一次執行才不會撞名
            out.add("    * def " + StateCleanup.FIXTURE_PATH + " = '" + collection + "/' + fixtureId");
            out.add("    Given path '" + collection + "/' + fixtureId");
        }

        List<String> columns = new ArrayList<>();
        for (ParamConstraint p : params) {
            if ("path".equals(p.in)) {
                if (!p.name.equals(idField)) columns.add(p.name);
            } else if ("header".equals(p.in)) {
                out.add("    And header " + p.name + " = '<" + p.name + ">'");
                columns.add(p.name);
            } else if ("query".equals(p.in)) {
                String column = queryColumn(p);
                out.add("    And param " + p.name + " = " + column);
                columns.add(column + "!");
            }
        }
        if (setsContentType) {
            out.add("    And header Content-Type = " + CONTENT_TYPE_COLUMN);
            columns.add(CONTENT_TYPE_COLUMN + "!");
        }
        if (hasBody) {
            out.add("    And request " + BODY_COLUMN);
            columns.add(BODY_COLUMN + "!");
        }
        if (fixturePost != null) columns.add(FIXTURE_COLUMN + "!");
        out.add("    When method " + ep.method.toLowerCase());
        out.add("    Then " + StatusSets.matchForClass(cls));
        out.add("    Examples:");
        out.add("      | " + String.join(" | ", columns) + " |");

        Set<String> seen = new LinkedHashSet<>();
        for (TestRow r : rows) {
            List<String> cells = new ArrayList<>();
            for (ParamConstraint p : params) {
                String v = r.values().get(p.name);
                if (p.name.equals(idField) && "path".equals(p.in)) continue;
                if ("path".equals(p.in) || "header".equals(p.in)) cells.add(v == null ? "" : escape(v));
                else if ("query".equals(p.in)) cells.add(escape(queryCell(v)));
            }
            if (setsContentType) cells.add(escape(jsonString(contentType(r.values()))));
            if (hasBody) cells.add(escape(bodyCell(ep, r.values())));
            if (fixturePost != null) cells.add(escape(r.values().get(SpecialValues.FIXTURE)));
            String line = "      | " + String.join(" | ", cells) + " |";
            if (seen.add(line)) out.add(line);
        }
        return out;
    }

    /** decode 的公開版本：修復工具要比對 ! 欄位改了哪些參數時用。 */
    public static Map<String, String> decodeCell(SwaggerSpec.Endpoint ep, String header, String cell) {
        return decode(ep, header, cell);
    }

    /** 把 ! 欄位的儲存格還原成「參數 → 值」，統計覆蓋率時用；沒帶的欄位是 SpecialValues.MISSING。 */
    static Map<String, String> decode(SwaggerSpec.Endpoint ep, String header, String cell) {
        Map<String, String> out = new LinkedHashMap<>();
        String column = header.substring(0, header.length() - 1);
        if (FIXTURE_COLUMN.equals(column)) {
            out.put(StateCleanup.idField(ep), SpecialValues.CREATED);
            return out;
        }
        JsonNode node;
        try {
            node = JSON.readTree(cell.replace("\\|", "|"));
        } catch (JsonProcessingException e) {
            return out;
        }
        if (column.startsWith(QUERY_PREFIX)) {
            for (ParamConstraint p : ParamRowValidator.rowParams(ep))
                if ("query".equals(p.in) && queryColumn(p).equals(column)) out.put(p.name, decodeLeaf(node));
        } else if (BODY_COLUMN.equals(column) && node != null && node.isObject()) {
            flatten(node, "", out);
            for (ParamConstraint p : ParamRowValidator.rowParams(ep))
                if ("body".equals(p.in)) out.putIfAbsent(p.name, SpecialValues.MISSING);
        }
        return out;
    }

    private static void flatten(JsonNode node, String prefix, Map<String, String> out) {
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> e = fields.next();
            String name = prefix + e.getKey();
            JsonNode v = e.getValue();
            if (v.isObject()) {
                flatten(v, name + ".", out);
            } else if (v.isArray()) {
                if (v.isEmpty()) continue;
                if (v.get(0).isObject()) flatten(v.get(0), name + "[].", out);
                else out.put(name, decodeLeaf(v.get(0)));
            } else {
                out.put(name, decodeLeaf(v));
            }
        }
    }

    private static String decodeLeaf(JsonNode v) {
        if (v == null || v.isNull()) return SpecialValues.NULL;
        String s = v.asText();
        return SpecialValues.BLANK_TEXT.equals(s) ? SpecialValues.BLANK : s;
    }

    private static String queryColumn(ParamConstraint p) {
        return QUERY_PREFIX + p.name.replaceAll("\\W", "_");
    }

    /** 不合 JSON 的 body 要用字串送，這時候 Karate 不會自己帶 JSON 的 Content-Type。 */
    private static String contentType(Map<String, String> values) {
        String declared = values.get(SpecialValues.CONTENT_TYPE);
        if (declared != null) return declared;
        String raw = values.get(SpecialValues.BODY);
        return raw != null && !SpecialValues.MISSING.equals(raw) && !isObjectOrArray(raw) ? JSON_CONTENT_TYPE : null;
    }

    private static String queryCell(String v) {
        if (v == null || SpecialValues.MISSING.equals(v) || SpecialValues.NULL.equals(v)) return "null";
        return jsonString(SpecialValues.BLANK.equals(v) ? SpecialValues.BLANK_TEXT : v);
    }

    private static String bodyCell(SwaggerSpec.Endpoint ep, Map<String, String> values) {
        String raw = values.get(SpecialValues.BODY);
        if (raw != null) {
            if (SpecialValues.MISSING.equals(raw)) return "null";
            return isObjectOrArray(raw) ? raw : jsonString(raw);
        }
        ObjectNode tree = RequestBody.tree(ep, values);
        return tree == null ? "null" : tree.toString();
    }

    private static boolean isObjectOrArray(String raw) {
        try {
            JsonNode n = JSON.readTree(raw);
            return n != null && (n.isObject() || n.isArray());
        } catch (JsonProcessingException e) {
            return false;
        }
    }

    private static String jsonString(String v) {
        if (v == null) return "null";
        return JSON.getNodeFactory().textNode(v).toString();
    }

    private static String escape(String cell) {
        return cell.replace("|", "\\|");
    }
}
