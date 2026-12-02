package Karate;

import Karate.tools.*;
import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** 物件規則和特殊值：對嚴格驗證的 API 跑完 B 線 → 合併 → Karate 真實測試。 */
class ObjectRulesFlowTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static HttpServer server;
    private static String base;
    private static final List<String> received = Collections.synchronizedList(new ArrayList<>());

    private static final String SWAGGER = """
            {"openapi":"3.0.0","servers":[{"url":"http://placeholder"}],"paths":{
              "/users":{"post":{
                "parameters":[{"name":"tag-name","in":"query","schema":{"type":"string","maxLength":30}}],
                "requestBody":{"content":{"application/json":{"schema":{"$ref":"#/components/schemas/User"}}}},
                "responses":{"201":{"description":"ok"},"400":{"description":"bad"}}}}},
              "components":{"schemas":{
                "User":{"type":"object","required":["name","items"],"additionalProperties":false,"properties":{
                  "name":{"type":"string","minLength":1,"maxLength":40},
                  "age":{"type":"integer","minimum":0,"maximum":120},
                  "address":{"$ref":"#/components/schemas/Address"},
                  "tags":{"type":"array","maxItems":3,"items":{"type":"string"}},
                  "items":{"type":"array","minItems":1,"maxItems":2,"items":{"type":"object","required":["sku"],
                    "properties":{"sku":{"type":"string","pattern":"^P-\\\\d{3}$"}}}}}},
                "Address":{"type":"object","required":["city"],"additionalProperties":false,"properties":{
                  "city":{"type":"string","minLength":1,"maxLength":20},
                  "zip":{"type":"string","maxLength":5}}}}}}
            """;

    @BeforeAll
    static void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/users", ObjectRulesFlowTest::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    /** 真的照 Swagger 驗證的 API，只有 additionalProperties、長度、型別都對才回 201。 */
    private static void handle(HttpExchange x) throws IOException {
        String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String query = x.getRequestURI().getRawQuery();
        received.add(query + " | " + x.getRequestHeaders().getFirst("Content-Type") + " | " + body);
        int status;
        try {
            status = validate(x.getRequestHeaders().getFirst("Content-Type"), body, query) ? 201 : 400;
        } catch (Exception e) {
            status = 400;
        }
        x.sendResponseHeaders(status, -1);
        x.close();
    }

    private static boolean validate(String contentType, String body, String query) throws Exception {
        if (contentType == null || !contentType.contains("application/json")) return false;
        if (query != null && query.startsWith("tag-name=")) {
            String v = URLDecoder.decode(query.substring(9), StandardCharsets.UTF_8);
            if (v.isBlank() || v.length() > 30 || v.contains("'") || v.contains("<")) return false;
        }
        JsonNode u = JSON.readTree(body);
        if (u == null || !u.isObject()) return false;
        for (var it = u.fieldNames(); it.hasNext(); )
            if (!List.of("name", "age", "address", "tags", "items").contains(it.next())) return false;
        JsonNode name = u.get("name");
        if (name == null || !name.isTextual() || name.asText().isBlank() || name.asText().length() > 40) return false;
        JsonNode age = u.get("age");
        if (age != null && (!age.isInt() || age.asInt() < 0 || age.asInt() > 120)) return false;
        JsonNode a = u.get("address");
        if (a != null) {
            if (!a.isObject()) return false;
            for (var it = a.fieldNames(); it.hasNext(); ) if (!List.of("city", "zip").contains(it.next())) return false;
            JsonNode city = a.get("city");
            if (city == null || !city.isTextual() || city.asText().isBlank() || city.asText().length() > 20) return false;
            JsonNode zip = a.get("zip");
            if (zip != null && (!zip.isTextual() || zip.asText().length() > 5)) return false;
        }
        JsonNode tags = u.get("tags");
        if (tags != null) {
            if (!tags.isArray() || tags.size() > 3) return false;
            for (JsonNode t : tags) if (!t.isTextual()) return false;
        }
        JsonNode items = u.get("items");
        if (items == null || !items.isArray() || items.isEmpty() || items.size() > 2) return false;
        for (JsonNode i : items) {
            if (!i.isObject() || !i.path("sku").isTextual() || !i.path("sku").asText().matches("P-\\d{3}")) return false;
        }
        return true;
    }

    private static SwaggerSpec spec() {
        return SwaggerSpec.parse(SWAGGER.replace("http://placeholder", base));
    }

    @Test
    void nestedFieldsAreExpandedWithRequiredInfo() {
        SwaggerSpec.Endpoint ep = spec().endpoint("POST /users");
        List<String> names = ep.params.stream().map(p -> p.name).collect(Collectors.toList());
        assertTrue(names.containsAll(List.of("name", "age", "address.city", "address.zip", "tags", "items[].sku")), names.toString());

        ParamConstraint city = ep.param("address.city");
        assertFalse(city.required, "address 是選填，整條路徑不是必填");
        assertTrue(city.requiredInParent);
        assertTrue(ep.param("items[].sku").required, "items 必填、sku 必填");

        SwaggerSpec.BodyField items = ep.body.children.stream().filter(f -> f.name.equals("items")).findFirst().orElseThrow();
        assertEquals(1, items.minItems);
        assertEquals(2, items.maxItems);
        assertTrue(ep.body.closed);
    }

    @Test
    void bodyIsBuiltFromPathNames() {
        SwaggerSpec.Endpoint ep = spec().endpoint("POST /users");
        String body = RequestBody.text(ep, Map.of("name", "a", "age", SpecialValues.NULL, "address.city", "台北",
                "address.zip", SpecialValues.MISSING, "items[].sku", "P-001", "tags", SpecialValues.BLANK));
        assertEquals("{\"name\":\"a\",\"age\":null,\"address\":{\"city\":\"台北\"},\"tags\":[\"   \"],\"items\":[{\"sku\":\"P-001\"}]}", body);
        assertNull(RequestBody.text(ep, Map.of(SpecialValues.BODY, SpecialValues.MISSING)));
    }

    @Test
    void objectRulesFollowTheSwagger() {
        Map<String, String> byWhy = ObjectRules.rows(spec().endpoint("POST /users")).stream()
                .collect(Collectors.toMap(ObjectRules.Row::why, ObjectRules.Row::cls, (a, b) -> a));
        for (String why : List.of("物件: 空物件", "物件: body 是 null", "物件: body 是字串", "物件: 多一個未定義屬性", "address: 空物件", "address: 物件換成字串",
                "address: 多一個未定義屬性", "items: 空陣列", "items: 不是陣列", "items: 多於 maxItems",
                "tags: 多於 maxItems"))
            assertEquals(TestRow.NEG_4XX, byWhy.get(why), why);
        for (String why : List.of("最大物件（含全部選填）", "最小物件（只有必填）", "tags: 空陣列", "tags: 等於 maxItems"))
            assertEquals(TestRow.POSITIVE, byWhy.get(why), why);
        assertFalse(byWhy.containsKey("物件: 多 10 個未定義屬性"), "有寫 additionalProperties: false，多一個就夠了");
    }

    @Test
    void nestedRequiredMissingNeedsItsObjectToBePresent() {
        SwaggerSpec.Endpoint ep = spec().endpoint("POST /users");
        // address 整個沒帶：合法
        assertTrue(ParamRowValidator.check(ep, TestRow.POSITIVE,
                Map.of("address.city", SpecialValues.MISSING, "address.zip", SpecialValues.MISSING), "", "program", false, false).accepted());
        // address 有帶 zip、缺 city：違規
        assertFalse(ParamRowValidator.check(ep, TestRow.POSITIVE,
                Map.of("address.city", SpecialValues.MISSING, "address.zip", "12345"), "", "program", false, false).accepted());
        assertTrue(ParamRowValidator.check(ep, TestRow.NEG_4XX,
                Map.of("address.city", SpecialValues.MISSING, "address.zip", "12345"), "", "program", false, false).accepted());
    }

    @Test
    void onlyTheProgramCanSendWholeBodies() {
        SwaggerSpec.Endpoint ep = spec().endpoint("POST /users");
        assertFalse(ParamRowValidator.check(ep, TestRow.NEG_4XX, Map.of(SpecialValues.BODY, "{}"), "x", "llm", false, false).accepted());
    }

    /** 真實執行和預期不同是測試找到的問題：修復不能改預期，要照實回報。 */
    @Test
    void statusRepairReportsInsteadOfChangingExpectations() {
        SwaggerSpec spec = spec();
        String swagger = SWAGGER.replace("http://placeholder", base);
        ParamTable table = new ParamAgent(null).generate(swagger,
                new SwaggerConstraintAnalyzer().decideStrategies(swagger), "", "", null);
        // 把一個正向 Outline 的預期改成拒絕，這些列真實執行一定和預期不同
        String script = SkeletonMerger.merge("Feature: objects\n\n  Background:\n    * url '" + base + "'\n", table, spec).content
                .replaceFirst(java.util.regex.Pattern.quote(StatusSets.POSITIVE_MATCH), java.util.regex.Matcher.quoteReplacement(StatusSets.NEG_4XX_MATCH));

        KarateExecutor executor = new KarateExecutor(KarateExecutor.ExecutorConfig.realRun()
                .executeTimeoutSeconds(120).connectTimeoutMs(2000).readTimeoutMs(3000));
        KarateExecutor.ExecutionResult first = executor.executeTest(script, "objects-before", KarateExecutor.TestMode.EXECUTE);
        assertTrue(first.getScenariosFailed() > 0, "預期和實際不同的列要失敗");

        ScriptStatusRepair.Result repaired = ScriptStatusRepair.repair(script, first.getScenarioRecords());
        assertFalse(repaired.changed(), "狀態碼不符不能改腳本");
        assertEquals(script, repaired.content);
        assertEquals(first.getScenariosFailed(), repaired.unresolved.size(), repaired.unresolved.toString());
    }

    /** 重點：B 線 HTTP 驗證後的參數表，合併成腳本給 Karate 真實跑，每一列的結果都要一樣。 */
    @Test
    void verifiedRowsPassOnRealKarate() {
        SwaggerSpec spec = spec();
        String swagger = SWAGGER.replace("http://placeholder", base);
        ParamTable table = new ParamAgent(null).generate(swagger,
                new SwaggerConstraintAnalyzer().decideStrategies(swagger), "", "", null);
        assertTrue(table.size() > 30, table.summary());

        ParamHttpVerifier.Report report = new ParamHttpVerifier(spec, base).verify(table);

        String skeleton = "Feature: objects\n\n  Background:\n    * url '" + base + "'\n";
        received.clear();
        String script = SkeletonMerger.merge(skeleton, report.table, spec).content;

        assertTrue(script.contains("reqBody!"), script);
        assertTrue(script.contains("And param tag-name = q_tag_name"), script);

        KarateExecutor.ExecutionResult run = new KarateExecutor(KarateExecutor.ExecutorConfig.realRun()
                .executeTimeoutSeconds(120).connectTimeoutMs(2000).readTimeoutMs(3000))
                .executeTest(script, "objects", KarateExecutor.TestMode.EXECUTE);
        TestFindings.onlyRejectionsTheApiDidNotMake(run);
        assertTrue(run.getScenariosPassed() > 30, run.getSummary());

        // 特殊值真的原樣送到 API
        String all = String.join("\n", received);
        assertTrue(all.contains("\"age\":\"abc\""), "數字欄位的異常值");
        assertTrue(all.contains("\"name\":\"' OR 1=1\"") || all.contains("' OR 1=1"), "SQL 注入");
        assertTrue(all.contains("\"address\":{\"city\""), "巢狀物件");
        assertTrue(all.contains("\"undefinedField\":\"x\""), "多出屬性");
        assertTrue(all.contains("{\"sku\":\"P-123\"},{\"sku\":\"P-123\"},{\"sku\":\"P-123\"}"), "多於 maxItems 不能被改寫");

        // 覆蓋率統計看得懂新的欄位
        Map<String, Object> metrics = RunMetrics.analyzeScript(script, spec);
        assertEquals(metrics.get("paramsTotal"), metrics.get("paramsInScript"), metrics.toString());
        assertEquals(metrics.get("paramsTotal"), metrics.get("paramsWithValidValue"), metrics.toString());
        assertEquals(metrics.get("paramsThatCanBeViolated"), metrics.get("paramsWithInvalidValue"), metrics.toString());
    }
}
