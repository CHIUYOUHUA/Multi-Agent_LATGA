package Karate.tools;

import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;

import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把 Swagger / OpenAPI（JSON 或 YAML）解析成結構化資料，全專案要讀規格都走這裡。
 *
 * 處理的內容：$ref、路徑層級的 parameters、OpenAPI 3 的 requestBody、
 * Swagger 2 的 body / formData 參數、路徑模板裡有但沒宣告的參數。
 * requestBody 只展開第一層的純量欄位（in = "body"），巢狀物件不展開。
 */
public final class SwaggerSpec {

    private static final String[] METHODS = {"get", "post", "put", "delete", "patch"};
    private static final int MAX_REF_DEPTH = 16;
    private static final Pattern TEMPLATE_PARAM = Pattern.compile("\\{([^}]+)}");

    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(JsonReadFeature.ALLOW_TRAILING_COMMA)
            .enable(JsonReadFeature.ALLOW_JAVA_COMMENTS)
            .build();
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    /** 一個端點（"GET /pets/{id}"）與它的所有參數。 */
    public static final class Endpoint {
        public final String key;
        public final String method;
        public final String path;
        public final String summary;
        /** 沒有寫就是 null */
        public final String operationId;
        public final List<ParamConstraint> params;
        /** body 的結構；沒有 JSON 物件 body 是 null */
        public final BodyField body;
        /**
         * 物件層級的說明：欄位名稱的前綴（最上層是 ""，陣列元素是 "schedule[]."）→ 說明。
         * 操作本身的 summary / description 放在 {@link #OPERATION_SCOPE}。找參數之間的依賴時用。
         */
        public final Map<String, String> descriptions = new LinkedHashMap<>();
        public static final String OPERATION_SCOPE = "#operation";

        Endpoint(String method, String path, String summary, String operationId, List<ParamConstraint> params, BodyField body) {
            this.method = method;
            this.path = path;
            this.key = method + " " + path;
            this.summary = summary;
            this.operationId = operationId;
            this.params = new ArrayList<>(params);
            this.body = body;
        }

        /**
         * 放進 Agent 提出的參數。
         * @param replaces 要被取代的參數名稱，可為 null；和 p 同名的參數也會被取代
         * @return 被取代的參數，還原時用；沒有是 null
         */
        public ParamConstraint putParam(String replaces, ParamConstraint p) {
            ParamConstraint old = replaces == null ? null : param(replaces);
            if (old == null) old = param(p.name);
            if (old == null) {
                params.add(p);
            } else {
                params.set(params.indexOf(old), p);
            }
            return old;
        }

        /** putParam 的反向：確認不了的參數要拿掉，被取代的放回去。 */
        public void undoPut(ParamConstraint p, ParamConstraint old) {
            int i = params.indexOf(p);
            if (i < 0) return;
            if (old == null) params.remove(i);
            else params.set(i, old);
        }

        public ParamConstraint param(String name) {
            for (ParamConstraint p : params) if (p.name.equals(name)) return p;
            String f = SkeletonMerger.fuzzy(name);
            for (ParamConstraint p : params) if (SkeletonMerger.fuzzy(p.name).equals(f)) return p;
            return null;
        }
    }

    /** body 裡的一個欄位，物件和陣列規則靠它知道結構（$ref 已經解開）。 */
    public static final class BodyField {
        public enum Kind { OBJECT, ARRAY, OTHER }

        public final String name;
        public final boolean required;
        public final boolean nullable;
        public final Kind kind;
        /** additionalProperties: false */
        public final boolean closed;
        public final Integer minItems;
        public final Integer maxItems;
        /** 物件的屬性；物件陣列是元素的屬性 */
        public final List<BodyField> children;

        BodyField(String name, boolean required, boolean nullable, Kind kind, boolean closed,
                  Integer minItems, Integer maxItems, List<BodyField> children) {
            this.name = name;
            this.required = required;
            this.nullable = nullable;
            this.kind = kind;
            this.closed = closed;
            this.minItems = minItems;
            this.maxItems = maxItems;
            this.children = children;
        }
    }

    /** $ref 可能指回自己，展開到這個深度就停。 */
    private static final int MAX_BODY_DEPTH = 4;

    /** Swagger 有沒有寫這個端點會回這個狀態碼（包含 4XX 這種範圍寫法）。 */
    public boolean declaresStatus(Endpoint ep, int status) {
        if (root == null || ep == null) return false;
        JsonNode responses = root.path("paths").path(ep.path).path(ep.method.toLowerCase()).path("responses");
        return responses.has(String.valueOf(status)) || responses.has(status / 100 + "XX");
    }

    /** 套用真實 API 確認過的參數。每次解析都是新的物件，用到參數的步驟都要套用。 */
    public SwaggerSpec withConfirmed(List<DeclaredParam> confirmed) {
        for (DeclaredParam d : confirmed) {
            Endpoint ep = endpoint(d.endpointKey());
            if (ep != null) ep.putParam(d.replaces(), d.param());
        }
        return this;
    }

    /** Swagger 要求的認證方式；沒有要求是空的。 */
    public List<ApiAuth.Scheme> authSchemes() {
        if (root == null) return List.of();
        Set<String> names = new LinkedHashSet<>();
        collectSecurityNames(root.path("security"), names);
        for (JsonNode pathItem : root.path("paths"))
            for (JsonNode op : pathItem) collectSecurityNames(op.path("security"), names);

        JsonNode defs = root.path("components").path("securitySchemes");
        if (!defs.isObject()) defs = root.path("securityDefinitions");
        List<ApiAuth.Scheme> out = new ArrayList<>();
        for (String name : names) {
            JsonNode d = resolve(defs.path(name));
            String type = d.path("type").asText("");
            if ("apiKey".equals(type)) {
                out.add(new ApiAuth.Scheme(d.path("in").asText("header"), d.path("name").asText(name), ""));
            } else if ("basic".equals(type) || "basic".equalsIgnoreCase(d.path("scheme").asText(""))) {
                out.add(new ApiAuth.Scheme("header", "Authorization", "Basic "));
            } else if ("http".equals(type) || "oauth2".equals(type) || "openIdConnect".equals(type)) {
                out.add(new ApiAuth.Scheme("header", "Authorization", "Bearer "));
            }
        }
        return out;
    }

    private static void collectSecurityNames(JsonNode security, Set<String> names) {
        for (JsonNode requirement : security) requirement.fieldNames().forEachRemaining(names::add);
    }

    /** enum 裡和欄位自己的約束矛盾、被忽略的值。 */
    public List<String> droppedEnumValues() {
        List<String> out = new ArrayList<>();
        for (Endpoint ep : endpoints.values())
            for (ParamConstraint p : ep.params)
                p.droppedEnumValues.forEach(v -> out.add(ep.key + " " + p.name + " 的 \"" + v + "\""));
        return out;
    }

    private BodyField currentBody;
    /** 解析中的端點的物件層級說明（前綴 → 說明） */
    private Map<String, String> currentDescriptions = new LinkedHashMap<>();
    private final JsonNode root;
    private final String parseError;
    private final Map<String, Endpoint> endpoints = new LinkedHashMap<>();

    private SwaggerSpec(JsonNode root, String parseError) {
        this.root = root;
        this.parseError = parseError;
        if (root != null) readEndpoints();
    }

    /** 解析失敗不丟例外：回傳空規格，parseError() 說明原因。 */
    public static SwaggerSpec parse(String content) {
        if (content == null || content.isBlank()) return new SwaggerSpec(null, "規格是空的");
        try {
            String t = content.trim();
            JsonNode node = (t.startsWith("{") ? JSON : YAML).readTree(t);
            if (node == null || !node.isObject()) return new SwaggerSpec(null, "規格不是物件");
            return new SwaggerSpec(node, null);
        } catch (Exception e) {
            return new SwaggerSpec(null, e.getMessage());
        }
    }

    public String parseError()                { return parseError; }
    public boolean isValid()                  { return root != null && parseError == null; }
    public Collection<Endpoint> endpoints()   { return endpoints.values(); }
    public Set<String> endpointKeys()         { return endpoints.keySet(); }

    public Endpoint endpoint(String key) {
        if (key == null) return null;
        String s = key.trim().replaceAll("\\s+", " ");
        int sp = s.indexOf(' ');
        if (sp > 0) s = s.substring(0, sp).toUpperCase() + s.substring(sp);
        return endpoints.get(s);
    }

    /**
     * 腳本裡的一次呼叫對應到哪個端點；對不上回傳 null。
     * 同時符合多個端點時選最具體的（/pets/findByStatus 優先於 /pets/{id}）。
     */
    public Endpoint matchEndpoint(String method, String scriptPath) {
        Endpoint best = null;
        int bestLiterals = -1;
        for (Endpoint e : endpoints.values()) {
            if (!e.method.equalsIgnoreCase(method) || !pathMatches(scriptPath, e.path)) continue;
            int literals = 0;
            for (String seg : SkeletonMerger.segments(e.path)) if (!seg.contains("{}")) literals++;
            if (literals > bestLiterals) {
                best = e;
                bestLiterals = literals;
            }
        }
        return best;
    }

    /**
     * 腳本的路徑是否對得上 Swagger 路徑。
     * 腳本可以多一段前綴（server 的 basePath），也可以把路徑參數寫成實際值（/pets/123）；
     * 但腳本的 &lt;id&gt; 不算符合 Swagger 的固定片段（/pets/&lt;id&gt; 不是 /pets/findByStatus）。
     */
    public static boolean pathMatches(String scriptPath, String specPath) {
        if (scriptPath == null || specPath == null) return false;
        List<String> script = SkeletonMerger.segments(scriptPath);
        List<String> spec = SkeletonMerger.segments(specPath);
        int offset = script.size() - spec.size();
        if (offset < 0) return false;
        for (int i = 0; i < spec.size(); i++) {
            String a = script.get(offset + i), b = spec.get(i);
            boolean same = b.contains("{}") ? segmentFits(a, b) : a.equalsIgnoreCase(b);
            if (!same) return false;
        }
        return true;
    }

    /** Swagger 片段含參數：{} 整段參數什麼值都行；{}.jpg 這種要比對固定的部分。 */
    private static boolean segmentFits(String actual, String template) {
        if (template.equals("{}")) return true;
        String regex = ("\\Q" + template + "\\E").replace("{}", "\\E.*\\Q");
        return actual.matches("(?i)" + regex);
    }

    public Set<String> paths() {
        Set<String> out = new LinkedHashSet<>();
        for (Endpoint e : endpoints.values()) out.add(e.path);
        return out;
    }

    /** paths 區段的完整 JSON（YAML 規格也轉成 JSON）；沒有就回傳空字串。 */
    public String pathsJson() {
        return root != null && root.path("paths").isObject() ? root.path("paths").toString() : "";
    }

    /** 絕對的 server URL（尾端不含 /）；規格只寫相對路徑或沒寫時回傳 null。 */
    public String serverUrl() {
        if (root == null) return null;
        JsonNode s = root.path("servers").path(0);
        if (s.hasNonNull("url")) {
            String url = s.get("url").asText();
            Iterator<Map.Entry<String, JsonNode>> vars = s.path("variables").fields();
            while (vars.hasNext()) {
                Map.Entry<String, JsonNode> v = vars.next();
                url = url.replace("{" + v.getKey() + "}", v.getValue().path("default").asText(""));
            }
            url = url.replaceAll("/+$", "");
            return url.matches("(?i)^https?://.+") ? url : null;
        }
        if (root.hasNonNull("host")) {
            String scheme = root.path("schemes").path(0).asText("https");
            String base = root.path("basePath").asText("");
            return (scheme + "://" + root.get("host").asText() + base).replaceAll("/+$", "");
        }
        return null;
    }

    // ════════════════════════════════════════════════════════════════════════

    private void readEndpoints() {
        Iterator<Map.Entry<String, JsonNode>> paths = root.path("paths").fields();
        while (paths.hasNext()) {
            Map.Entry<String, JsonNode> pathEntry = paths.next();
            String path = pathEntry.getKey();
            if (!path.startsWith("/")) continue;
            JsonNode pathItem = resolve(pathEntry.getValue());

            for (String m : METHODS) {
                JsonNode op = pathItem.get(m);
                if (op == null || !op.isObject()) continue;

                // key = 名稱 + 位置；操作層級會蓋掉路徑層級的同名參數
                Map<String, ParamConstraint> params = new LinkedHashMap<>();
                currentBody = null;
                currentDescriptions = new LinkedHashMap<>();
                collectParameters(pathItem.path("parameters"), params);
                collectParameters(op.path("parameters"), params);
                collectRequestBody(op.path("requestBody"), params);
                addUndeclaredPathParams(path, params);

                String summary = op.path("summary").asText(op.path("description").asText(""));
                String operationId = op.hasNonNull("operationId") ? op.get("operationId").asText() : null;
                Endpoint ep = new Endpoint(m.toUpperCase(), path, summary, operationId, new ArrayList<>(params.values()), currentBody);
                ep.descriptions.putAll(currentDescriptions);
                String operationText = (op.path("summary").asText("") + "\n" + op.path("description").asText("")
                        + "\n" + resolve(op.path("requestBody")).path("description").asText("")).trim();
                if (!operationText.isEmpty()) ep.descriptions.put(Endpoint.OPERATION_SCOPE, operationText);
                endpoints.put(ep.key, ep);
            }
        }
    }

    private void collectParameters(JsonNode list, Map<String, ParamConstraint> out) {
        if (!list.isArray()) return;
        for (JsonNode raw : list) {
            JsonNode p = resolve(raw);
            String name = p.path("name").asText(null);
            String in = p.path("in").asText(null);
            if (name == null || in == null) continue;

            if ("body".equals(in)) {                     // Swagger 2 的 body 參數
                flattenBody(resolve(p.path("schema")), out);
                continue;
            }
            String location = "formData".equals(in) ? "body" : in;
            JsonNode schema = p.has("schema") ? mergedSchema(p.get("schema")) : p;
            out.put(name + "@" + location, build(name, location, p.path("required").asBoolean(false),
                    schema, p.path("description").asText(""), p));
        }
    }

    private void collectRequestBody(JsonNode requestBody, Map<String, ParamConstraint> out) {
        JsonNode rb = resolve(requestBody);
        JsonNode content = rb.path("content");
        if (!content.isObject() || content.isEmpty()) return;
        JsonNode media = content.has("application/json")
                ? content.get("application/json")
                : content.elements().next();
        flattenBody(media.path("schema"), out);
    }

    private void flattenBody(JsonNode rawSchema, Map<String, ParamConstraint> out) {
        JsonNode schema = mergedSchema(rawSchema);
        if (!schema.path("properties").isObject()) return;
        currentBody = new BodyField("", true, false, BodyField.Kind.OBJECT, isClosed(schema), null, null,
                flatten(schema, "", true, out, 0));
    }

    /** 巢狀欄位展開成路徑名稱：address.city、items[].sku。@param pathRequired 上面每一層都是必填 */
    private List<BodyField> flatten(JsonNode schema, String prefix, boolean pathRequired,
                                    Map<String, ParamConstraint> out, int depth) {
        Set<String> required = new LinkedHashSet<>();
        for (JsonNode r : schema.path("required")) required.add(r.asText());
        String objectDescription = schema.path("description").asText("");
        if (!objectDescription.isBlank()) currentDescriptions.put(prefix, objectDescription);

        List<BodyField> fields = new ArrayList<>();
        Iterator<Map.Entry<String, JsonNode>> props = schema.path("properties").fields();
        while (props.hasNext()) {
            Map.Entry<String, JsonNode> e = props.next();
            JsonNode prop = mergedSchema(e.getValue());
            if (prop.path("readOnly").asBoolean(false)) continue;
            String key = e.getKey();
            boolean isRequired = required.contains(key);
            boolean nullable = prop.path("nullable").asBoolean(false);
            String type = firstType(prop);
            String name = prefix + key;

            if ("object".equals(type) || prop.has("properties")) {
                List<BodyField> children = prop.has("properties") && depth < MAX_BODY_DEPTH
                        ? flatten(prop, name + ".", pathRequired && isRequired, out, depth + 1) : List.of();
                fields.add(new BodyField(key, isRequired, nullable, BodyField.Kind.OBJECT, isClosed(prop), null, null, children));
                continue;
            }
            Integer minItems = integer(prop, "minItems"), maxItems = integer(prop, "maxItems");
            if ("array".equals(type)) {
                JsonNode items = mergedSchema(prop.path("items"));
                List<BodyField> children = List.of();
                if (items.has("properties")) {
                    if (depth >= MAX_BODY_DEPTH) continue;
                    children = flatten(items, name + "[].", pathRequired && isRequired, out, depth + 1);
                }
                fields.add(new BodyField(key, isRequired, nullable, BodyField.Kind.ARRAY, false, minItems, maxItems, children));
                if (items.has("properties")) continue;
            } else {
                fields.add(new BodyField(key, isRequired, nullable, BodyField.Kind.OTHER, false, null, null, List.of()));
            }
            ParamConstraint p = build(name, "body", pathRequired && isRequired, prop, prop.path("description").asText(""), prop);
            p.requiredInParent = isRequired;
            p.nullable = nullable;
            out.put(name + "@body", p);
        }
        return fields;
    }

    private static boolean isClosed(JsonNode schema) {
        JsonNode extra = schema.get("additionalProperties");
        return extra != null && extra.isBoolean() && !extra.asBoolean();
    }

    private void addUndeclaredPathParams(String path, Map<String, ParamConstraint> out) {
        Matcher m = TEMPLATE_PARAM.matcher(path);
        while (m.find()) {
            String name = m.group(1);
            out.computeIfAbsent(name + "@path", k -> new ParamConstraint(
                    name, "path", true, "string", null, null, null, null, null, null));
        }
    }

    private ParamConstraint build(String name, String in, boolean required, JsonNode schema,
                                  String description, JsonNode exampleHolder) {
        JsonNode s = schema;
        String type = firstType(s);
        boolean isArray = "array".equals(type);
        if (isArray) {                      // 陣列參數：約束來自 items
            s = mergedSchema(s.path("items"));
            type = firstType(s);
        }

        List<String> enums = new ArrayList<>();
        for (JsonNode v : s.path("enum")) if (!v.isNull()) enums.add(v.asText());

        boolean exMin = s.path("exclusiveMinimum").asBoolean(false);
        boolean exMax = s.path("exclusiveMaximum").asBoolean(false);
        Double min = number(s, "minimum");
        Double max = number(s, "maximum");
        if (s.path("exclusiveMinimum").isNumber()) { min = s.get("exclusiveMinimum").asDouble(); exMin = true; }
        if (s.path("exclusiveMaximum").isNumber()) { max = s.get("exclusiveMaximum").asDouble(); exMax = true; }

        return new ParamConstraint(name, in, required, type, enums, min, max,
                integer(s, "minLength"), integer(s, "maxLength"),
                s.hasNonNull("pattern") ? s.get("pattern").asText() : null,
                s.hasNonNull("format") ? s.get("format").asText() : null,
                exMin, exMax, examplesOf(exampleHolder, schema), description, isArray);
    }

    private List<String> examplesOf(JsonNode holder, JsonNode schema) {
        Set<String> out = new LinkedHashSet<>();
        for (JsonNode n : new JsonNode[]{holder, schema}) {
            addScalar(out, n.get("example"));
            addScalar(out, n.get("x-example"));
            addScalar(out, n.get("default"));
            JsonNode examples = n.path("examples");
            if (examples.isArray()) for (JsonNode e : examples) addScalar(out, e);
            else if (examples.isObject()) for (JsonNode e : examples) addScalar(out, resolve(e).get("value"));
        }
        return new ArrayList<>(out);
    }

    private static void addScalar(Set<String> out, JsonNode v) {
        if (v != null && v.isValueNode() && !v.isNull()) out.add(v.asText());
    }

    /** 解開 $ref，並把 allOf 的欄位併成一個物件。 */
    private JsonNode mergedSchema(JsonNode raw) {
        JsonNode s = resolve(raw);
        if (!s.path("allOf").isArray()) return s;
        com.fasterxml.jackson.databind.node.ObjectNode merged = JSON.createObjectNode();
        com.fasterxml.jackson.databind.node.ObjectNode props = JSON.createObjectNode();
        com.fasterxml.jackson.databind.node.ArrayNode required = JSON.createArrayNode();
        List<JsonNode> parts = new ArrayList<>();
        s.get("allOf").forEach(parts::add);
        parts.add(s);
        for (JsonNode part : parts) {
            JsonNode r = part == s ? s : mergedSchema(part);
            Iterator<Map.Entry<String, JsonNode>> f = r.fields();
            while (f.hasNext()) {
                Map.Entry<String, JsonNode> e = f.next();
                if (e.getKey().equals("allOf") || e.getKey().equals("properties")
                        || e.getKey().equals("required")) continue;
                merged.set(e.getKey(), e.getValue());
            }
            props.setAll((com.fasterxml.jackson.databind.node.ObjectNode)
                    (r.path("properties").isObject() ? r.get("properties") : JSON.createObjectNode()));
            r.path("required").forEach(required::add);
        }
        merged.set("properties", props);
        merged.set("required", required);
        return merged;
    }

    /** 跟著 $ref 走到實際節點；循環或找不到時回傳空物件。 */
    private JsonNode resolve(JsonNode node) {
        JsonNode cur = node == null ? JSON.createObjectNode() : node;
        for (int depth = 0; depth < MAX_REF_DEPTH; depth++) {
            JsonNode ref = cur.get("$ref");
            if (ref == null || !ref.isTextual()) return cur;
            String pointer = ref.asText();
            if (!pointer.startsWith("#")) return JSON.createObjectNode();
            cur = root.at(pointer.substring(1));
            if (cur.isMissingNode()) return JSON.createObjectNode();
        }
        return JSON.createObjectNode();
    }

    private static String firstType(JsonNode schema) {
        JsonNode t = schema.path("type");
        if (t.isTextual()) return t.asText();
        if (t.isArray())                                 // OpenAPI 3.1：["string", "null"]
            for (JsonNode x : t) if (!"null".equals(x.asText())) return x.asText();
        return null;
    }

    private static Double number(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v != null && v.isNumber() ? v.asDouble() : null;
    }

    private static Integer integer(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v != null && v.isNumber() ? v.asInt() : null;
    }
}
