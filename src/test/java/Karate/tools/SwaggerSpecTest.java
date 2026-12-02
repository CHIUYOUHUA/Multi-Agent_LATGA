package Karate.tools;

import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SwaggerSpecTest {

    private static final String JSON = """
            {"openapi":"3.0.0","servers":[{"url":"https://api.test/v1/"}],
             "paths":{
              "/p/{id}":{
                "parameters":[{"name":"id","in":"path","required":true,"schema":{"type":"integer","minimum":1}}],
                "get":{"parameters":[{"$ref":"#/components/parameters/L"},
                                     {"name":"code","in":"query","schema":{"type":"string","pattern":"^\\\\d+$"}},
                                     {"name":"n","in":"query","schema":{"type":"integer","enum":[1,2]}}],
                       "responses":{}},
                "post":{"requestBody":{"content":{"application/json":{"schema":{"$ref":"#/components/schemas/Pet"}}}},
                        "responses":{}}},
              "/q/{a}/{b}":{"get":{"responses":{}}},
              "/health":{"get":{"responses":{}}}},
             "components":{
              "parameters":{"L":{"name":"limit","in":"query","schema":{"type":"integer","maximum":50,"default":10}}},
              "schemas":{"Pet":{"type":"object","required":["name"],
                 "properties":{"name":{"type":"string","maxLength":3},"id":{"type":"integer","readOnly":true},
                               "owner":{"type":"object","properties":{"x":{"type":"string"}}}}}}}}
            """;

    @Test
    void resolvesRefsPathLevelParamsAndBody() {
        SwaggerSpec spec = SwaggerSpec.parse(JSON);
        assertTrue(spec.isValid());
        assertEquals("https://api.test/v1", spec.serverUrl());
        assertEquals(List.of("GET /p/{id}", "POST /p/{id}", "GET /q/{a}/{b}", "GET /health"),
                List.copyOf(spec.endpointKeys()));

        SwaggerSpec.Endpoint get = spec.endpoint("get   /p/{id}");
        assertEquals(1.0, get.param("id").minimum);
        assertEquals(50.0, get.param("limit").maximum);
        assertEquals(List.of("10"), get.param("limit").examples);

        SwaggerSpec.Endpoint post = spec.endpoint("POST /p/{id}");
        assertEquals("body", post.param("name").in);
        assertTrue(post.param("name").required);
        assertEquals(3, post.param("name").maxLength);
        assertNull(post.param("owner"), "巢狀物件不展開");
        assertNull(spec.endpoint("POST /p/{id}").param("nonexistent"));

        assertEquals(2, spec.endpoint("GET /q/{a}/{b}").params.size(), "沒宣告的路徑參數也要出現");
        assertTrue(spec.endpoint("GET /health").params.isEmpty());
    }

    @Test
    void validationUsesRealPatternAndNumericEnum() {
        SwaggerSpec.Endpoint get = SwaggerSpec.parse(JSON).endpoint("GET /p/{id}");
        assertNull(get.param("code").validate("123"));
        assertNotNull(get.param("code").validate("abc"));
        assertNull(get.param("n").validate("2"));
        assertNotNull(get.param("n").validate("3"));
    }

    @Test
    void yamlEnumAndSwagger2() {
        String yaml = """
                openapi: 3.0.0
                paths:
                  /p:
                    get:
                      parameters:
                        - name: st
                          in: query
                          schema:
                            type: string
                            enum:
                              - a
                              - b
                            minLength: 1
                      responses:
                        '200':
                          description: ok
                          content:
                            application/json:
                              schema:
                                type: object
                                required: [z]
                                properties:
                                  z: {type: string, maximum: 9}
                """;
        ParamConstraint st = SwaggerSpec.parse(yaml).endpoint("GET /p").param("st");
        assertEquals(List.of("a", "b"), st.enumValues);
        assertEquals(1, st.minLength);
        assertNull(st.maximum, "responses 的欄位不能混進參數");

        String swagger2 = """
                {"swagger":"2.0","host":"api.test","basePath":"/v2","schemes":["http"],
                 "paths":{"/x":{"post":{"parameters":[
                    {"in":"body","name":"body","schema":{"type":"object","properties":{"a":{"type":"string"}}}},
                    {"in":"query","name":"q","type":"integer","maximum":5}],"responses":{}}}}}
                """;
        SwaggerSpec s2 = SwaggerSpec.parse(swagger2);
        assertEquals("http://api.test/v2", s2.serverUrl());
        assertEquals(5.0, s2.endpoint("POST /x").param("q").maximum);
        assertEquals("body", s2.endpoint("POST /x").param("a").in);
    }

    @Test
    void badSpecDoesNotThrow() {
        SwaggerSpec bad = SwaggerSpec.parse("{not json");
        assertFalse(bad.isValid());
        assertTrue(bad.endpoints().isEmpty());
        assertTrue(new SwaggerConstraintAnalyzer().decideStrategies("{not json").isEmpty());
    }

    @Test
    void strategiesCoverBodyOnlyEndpointsAndRefs() {
        Map<String, SwaggerConstraintAnalyzer.EndpointStrategy> s = new SwaggerConstraintAnalyzer().decideStrategies(JSON);
        assertEquals(SwaggerConstraintAnalyzer.Strategy.EP_APPLICABLE, s.get("GET /p/{id}").strategy);
        assertEquals(SwaggerConstraintAnalyzer.Strategy.EP_APPLICABLE, s.get("POST /p/{id}").strategy);
        assertEquals(SwaggerConstraintAnalyzer.Strategy.ENUMERATION_ONLY, s.get("GET /q/{a}/{b}").strategy);
        assertEquals(List.of("a", "b"), s.get("GET /q/{a}/{b}").unconstrainedParams);
        assertEquals(SwaggerConstraintAnalyzer.Strategy.NO_PARAMS, s.get("GET /health").strategy);
    }

    @Test
    void parsesTheRealPetstoreSample() throws Exception {
        SwaggerSpec spec = SwaggerSpec.parse(Files.readString(Paths.get("src/test/resources", "petstore_swagger.json")));
        assertTrue(spec.isValid());
        assertEquals(19, spec.endpoints().size());
        SwaggerSpec.Endpoint findByStatus = spec.endpoint("GET /pet/findByStatus");
        assertEquals(List.of("available", "pending", "sold"), findByStatus.param("status").enumValues);
        assertEquals("body", spec.endpoint("POST /pet").param("name").in);
    }

    @Test
    void constraintValidation() {
        ParamConstraint i = new ParamConstraint("v", "query", true, "integer", null, 1.0, 10.0, null, null, null);
        assertNull(i.validate("10"));
        assertNotNull(i.validate("11"));
        assertNotNull(i.validate("1.5"));
        assertNotNull(i.validate(""));

        ParamConstraint unanchored = new ParamConstraint("v", "query", true, "string", null, null, null, null, null, "\\d+");
        assertNull(unanchored.validate("a1"), "OpenAPI 的 pattern 沒有錨點時是比對子字串");

        ParamConstraint exclusive = new ParamConstraint("v", "query", true, "number", null, 0.0, null, null, null, null,
                null, true, false, null, null);
        assertNotNull(exclusive.validate("0"));
        assertNull(exclusive.validate("0.5"));

        ParamConstraint date = new ParamConstraint("v", "query", true, "string", null, null, null, null, null, null,
                "date", false, false, null, null);
        assertNull(date.validate("2024-01-15"));
        assertNotNull(date.validate("2024-13-45"));
    }
}
