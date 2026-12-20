package Karate.micro;

import Karate.tools.SwaggerSpec;
import org.junit.jupiter.api.Test;

import java.util.AbstractMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class MicroserviceTest {

    private static final String STUDENTS = """
            {"openapi":"3.0.0","servers":[{"url":"http://localhost:9101"}],"paths":{
              "/api/students":{"post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object",
                 "required":["studentId","name"],"properties":{"studentId":{"type":"string","pattern":"^[A-Z]\\\\d{8}$"},"name":{"type":"string"}}}}}},
                 "responses":{"201":{"description":"ok"},"400":{"description":"bad"}}}},
              "/api/students/{studentId}":{"parameters":[{"name":"studentId","in":"path","required":true,"schema":{"type":"string"}}],
                 "get":{"responses":{"200":{"description":"ok"},"404":{"description":"no"}}},
                 "delete":{"responses":{"204":{"description":"ok"},"404":{"description":"no"},"409":{"description":"in use"}}}}}}
            """;

    private static final String ENROLLMENTS = """
            {"openapi":"3.0.0","servers":[{"url":"http://localhost:9103"}],"paths":{
              "/api/courses/{courseId}/enrollments":{"parameters":[{"name":"courseId","in":"path","required":true,"schema":{"type":"integer"}}],
                 "post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object","required":["studentId"],
                   "properties":{"studentId":{"type":"string"},"note":{"type":"string"}}}}}},
                   "responses":{"201":{"description":"ok"},"404":{"description":"no"}}}},
              "/api/courses/{courseId}/enrollments/{enrollmentId}":{"parameters":[
                 {"name":"courseId","in":"path","required":true,"schema":{"type":"integer"}},
                 {"name":"enrollmentId","in":"path","required":true,"schema":{"type":"integer"}}],
                 "delete":{"responses":{"204":{"description":"ok"}}}}}}
            """;

    private static final String GATEWAY = STUDENTS.replace("9101", "9100");

    private static final String ODG = """
            {"nodes":[{"id":1,"label":"POST /api/students"},{"id":2,"label":"GET /api/students/{studentId}"},
                      {"id":3,"label":"POST /api/courses/{courseId}/enrollments"}],
             "edges":[{"from":2,"to":1,"label":"StudentId"},{"from":3,"to":1,"label":"StudentId"}]}
            """;

    @Test
    void serviceNameComesFromTheFileName() {
        assertEquals("students", MicroTargets.serviceName("students.json"));
        assertEquals("courses", MicroTargets.serviceName("C:\\x\\openapi-courses.yaml"));
        assertEquals("order-service", MicroTargets.serviceName("Order_Service.swagger.json"));
    }

    @Test
    void bothMeansGatewayPlusEveryService() {
        Map<String, String> services = new LinkedHashMap<>();
        services.put("students.json", STUDENTS);
        services.put("enrollments.json", ENROLLMENTS);
        List<MicroTargets.Target> t = MicroTargets.plan(new AbstractMap.SimpleEntry<>("gateway.json", GATEWAY), services, ODG,
                MicroTargets.Where.BOTH);
        assertEquals(List.of("gateway", "students", "enrollments"), t.stream().map(MicroTargets.Target::name).toList());
        assertEquals("http://localhost:9100", t.get(0).serverUrl());
        // 學生服務的 ODG 只留自己的操作和兩端都在的邊
        assertTrue(t.get(1).odg().contains("GET /api/students/{studentId}"));
        assertFalse(t.get(1).odg().contains("enrollments"));
        assertEquals(1, MicroTargets.read(t.get(1).odg()).path("edges").size());
        // 選課服務只有一個節點，邊都不在
        assertEquals(0, MicroTargets.read(t.get(2).odg()).path("edges").size());
    }

    @Test
    void missingInputsAreReported() {
        assertThrows(IllegalArgumentException.class, () -> MicroTargets.plan(null, Map.of("s.json", STUDENTS), null, MicroTargets.Where.GATEWAY));
        assertThrows(IllegalArgumentException.class, () -> MicroTargets.plan(new AbstractMap.SimpleEntry<>("g.json", GATEWAY), Map.of(), null,
                MicroTargets.Where.SERVICES));
        assertThrows(IllegalArgumentException.class, () -> MicroTargets.Where.parse("nowhere"));
        assertEquals(MicroTargets.Where.BOTH, MicroTargets.Where.parse(null));
    }

    private static final String SDG = """
            {"dependencies":[
              {"from":"enrollments","operation":"POST /api/courses/{courseId}/enrollments","param":"studentId","to":"students","resource":"/api/students/{studentId}"},
              {"from":"students","operation":"DELETE /api/students/{studentId}","to":"enrollments"}]}
            """;

    @Test
    void sdgFileHasReferencesAndCalls() {
        ServiceDependencyGraph g = ServiceDependencyGraph.parse(SDG);
        assertEquals(2, g.edges().size());
        ServiceDependencyGraph.Edge e = g.edges().get(0);
        assertEquals("enrollments", e.from());
        assertEquals("POST /api/courses/{courseId}/enrollments", e.operation());
        assertEquals("studentId", e.param());
        assertEquals("students", e.to());
        assertEquals("/api/students/{studentId}", e.resource());
        assertEquals("reference", e.kind());
        assertEquals("call", g.edges().get(1).kind());
    }

    /** 基準列先找「服務名稱 操作」：兩個服務有同名操作時才不會拿錯。 */
    @Test
    void baseRowsOfTheServiceItselfComeFirst() {
        Map<String, Map<String, String>> bases = Map.of("GET /x", Map.of("v", "gateway"), "students GET /x", Map.of("v", "students"));
        assertEquals("students", ServiceDependencyGraph.base(bases, "students", "GET /x").get("v"));
        assertEquals("gateway", ServiceDependencyGraph.base(bases, "courses", "GET /x").get("v"));
    }

    @Test
    void eachReferenceGetsExistsDeletedMissingAndInUse() {
        Map<String, SwaggerSpec> specs = specs();
        Map<String, Map<String, String>> bases = new LinkedHashMap<>();
        bases.put("POST /api/students", Map.of("studentId", "B12345678", "name", "a"));
        bases.put("POST /api/courses/{courseId}/enrollments", Map.of("courseId", "2", "studentId", "B11000001"));
        ServiceDependencyGraph g = ServiceDependencyGraph.parse(SDG);
        String f = g.feature((service, op) -> specs.get(service) != null && specs.get(service).endpoint(op) != null ? specs.get(service) : null,
                Map.of("students", "http://localhost:9101", "enrollments", "http://localhost:9103"), bases, url -> 404);
        for (String tag : List.of("@ref-missing", "@ref-exists", "@ref-deleted", "@ref-in-use")) assertTrue(f.contains(tag), tag);
        assertTrue(f.contains("* set latgaBody.studentId = latgaRefId"));
        assertTrue(f.contains("'B99999999'"), "不存在的學號：數字換成 9，格式不變");
        assertTrue(f.contains("And path '/api/courses/2/enrollments/' + latgaCaller.enrollmentId"), "解除參照：刪掉剛建立的選課");
        assertTrue(f.contains("And path '/api/students/B12345678'"), "自己指定的學號：建立前先刪掉同一筆");
        assertTrue(g.notes().isEmpty(), g.notes().toString());
    }

    @Test
    void crossServiceScriptStatesCasesPerRelation() {
        Map<String, SwaggerSpec> specs = specs();
        Map<String, Map<String, String>> bases = new LinkedHashMap<>();
        bases.put("POST /api/students", Map.of("studentId", "B12345678", "name", "a"));
        bases.put("POST /api/courses/{courseId}/enrollments", Map.of("courseId", "2", "studentId", "B11000001"));
        String sdg = """
                {"dependencies":[
                  {"from":"enrollments","operation":"POST /api/courses/{courseId}/enrollments","param":"studentId","to":"students","resource":"/api/students/{studentId}"},
                  {"from":"enrollments","operation":"POST /api/courses/{courseId}/enrollments","param":"nope","to":"students","resource":"/api/students/{studentId}"},
                  {"from":"students","operation":"DELETE /api/students/{studentId}","to":"enrollments"}]}
                """;
        ServiceDependencyGraph.Generated g = ServiceDependencyGraph.parse(sdg).generate(
                (service, op) -> specs.get(service) != null && specs.get(service).endpoint(op) != null ? specs.get(service) : null,
                Map.of("students", "http://localhost:9101", "enrollments", "http://localhost:9103"), bases, url -> 404);
        assertEquals(2, g.relations().size());
        assertEquals(4, g.relations().get(0).cases(), "存在、剛刪除、不存在、被參照時不能刪");
        assertEquals(0, g.relations().get(1).cases());
        assertEquals("操作沒有這個參數", g.relations().get(1).note());
        assertEquals(1, g.calls().size());
        assertEquals(4, g.cases());
        assertEquals(1, g.relationsWithCases());
        assertEquals(4, Karate.tools.CaseCounts.levels(g.feature()).total(), "腳本裡的案例數和表頭一致");
        assertTrue(g.feature().contains("  # 案例數：共 4 個，1 條參照（另外 1 條沒有產生）\n"), g.feature());
        assertTrue(g.feature().contains("  #   關係 1：4 個　enrollments.POST /api/courses/{courseId}/enrollments 的 studentId → students"), g.feature());
        assertTrue(g.feature().contains("  #   關係 2：0 個　"), g.feature());
        assertTrue(g.feature().contains("  #   呼叫，只記錄、不產生測試：students.DELETE /api/students/{studentId} → enrollments（呼叫）"), g.feature());
        assertEquals(4, g.feature().split(" 關係 1\n", -1).length - 1, "每個案例標出屬於哪一條關係");
    }

    @Test
    void noMissingValueWhenEveryCandidateExists() {
        assertNull(ServiceDependencyGraph.missingValue("B11000001", null, "/api/students/{studentId}", "studentId",
                "http://x", url -> 200));
        assertEquals("99999999", ServiceDependencyGraph.missingValue("3", null, "/api/courses/{courseId}", "courseId",
                "http://x", url -> 404));
    }

    @Test
    void pathExpressionsMixValuesAndKarateExpressions() {
        assertEquals("'/api/courses/' + latgaRefId + '/enrollments'",
                ServiceDependencyGraph.pathExpr("/api/courses/{courseId}/enrollments", Map.of("courseId", "2"), Map.of("courseId", "latgaRefId")));
        assertEquals("'/api/students/' + latgaRefId",
                ServiceDependencyGraph.pathExpr("/api/students/{studentId}", Map.of(), Map.of("studentId", "latgaRefId")));
        assertEquals("'/api/courses/2/enrollments'",
                ServiceDependencyGraph.pathExpr("/api/courses/{courseId}/enrollments", Map.of("courseId", "2"), Map.of()));
    }

    private static Map<String, SwaggerSpec> specs() {
        Map<String, SwaggerSpec> specs = new LinkedHashMap<>();
        specs.put("students", SwaggerSpec.parse(STUDENTS));
        specs.put("enrollments", SwaggerSpec.parse(ENROLLMENTS));
        assertTrue(specs.values().stream().allMatch(SwaggerSpec::isValid));
        return specs;
    }

    @Test
    void gatewayFaultFailsOnlyThroughTheGateway() {
        Localization.Row ok = new Localization.Row("x", "1", "GET /api/students/{studentId}", false);
        Map<String, List<Localization.Row>> base = Map.of(
                "gateway", List.of(ok),
                "students", List.of(ok));
        Map<String, List<Localization.Row>> run = Map.of(
                "gateway", List.of(new Localization.Row("gateway", "1", "GET /api/students/{studentId}", true)),
                "students", List.of(ok));
        Map<String, Set<String>> owners = Map.of("students", Set.of("GET /api/students/{studentId}"));
        List<Localization.Finding> f = Localization.analyze(base, run, owners);
        assertEquals("gateway", f.get(0).verdict());
        assertEquals("gateway", Localization.overall(f));

        run = Map.of(
                "gateway", List.of(new Localization.Row("gateway", "1", "GET /api/students/{studentId}", true)),
                "students", List.of(new Localization.Row("students", "1", "GET /api/students/{studentId}", true)));
        assertEquals("service:students", Localization.overall(Localization.analyze(base, run, owners)));
    }

    @Test
    void crossServiceFailuresAreSplitByTheDirectCopy() {
        String op = "POST /api/courses/{courseId}/enrollments";
        Localization.Row ok = new Localization.Row("x", "1", op, false), bad = new Localization.Row("x", "1", op, true);
        Map<String, List<Localization.Row>> base = Map.of("cross-service", List.of(ok), "cross-service-direct", List.of(ok));
        Map<String, Set<String>> owners = Map.of("enrollments", Set.of(op));
        // 只有經過 gateway 的那份失敗 → gateway
        assertEquals("gateway", Localization.overall(Localization.analyze(base,
                Map.of("cross-service", List.of(bad), "cross-service-direct", List.of(ok)), owners)));
        // 直接送服務也失敗 → 這個操作所屬的服務
        List<Localization.Finding> f = Localization.analyze(base,
                Map.of("cross-service", List.of(bad), "cross-service-direct", List.of(bad)), owners);
        assertEquals("cross-service:enrollments", f.get(0).verdict());
        assertEquals("service:enrollments", Localization.overall(f));
    }

    @Test
    void directFailuresRuleOutTheGateway() {
        List<Localization.Finding> f = List.of(
                new Localization.Finding("POST /a", "gateway", List.of("gateway")),
                new Localization.Finding("PUT /a", "gateway", List.of("gateway")),
                new Localization.Finding("POST /b", "cross-service:enrollments", List.of("cross-service-direct")));
        assertEquals("service:enrollments", Localization.overall(f));
    }

    @Test
    void referencedValuesComeFromTheOwningService() {
        ServiceDependencyGraph g = ServiceDependencyGraph.parse("""
                {"dependencies": [
                  {"from": "enrollments", "operation": "POST /api/courses/{courseId}/enrollments", "param": "studentId", "to": "students", "resource": "/api/students/{studentId}"},
                  {"from": "enrollments", "operation": "GET /api/courses/{courseId}/enrollments", "param": "courseId", "to": "courses", "resource": "/api/courses/{courseId}"},
                  {"from": "enrollments", "operation": "POST /api/courses/{courseId}/enrollments", "to": "notifier"},
                  {"from": "students", "operation": "DELETE /api/students/{studentId}", "to": "enrollments"}
                ]}""");
        Map<String, String> urls = Map.of("students", "http://s:1/", "courses", "http://c:2", "enrollments", "http://e:3");
        List<String> asked = new java.util.ArrayList<>();
        List<RelatedValues.Source> s = RelatedValues.sources(g, "enrollments", urls, url -> {
            asked.add(url);
            return url.endsWith("/api/students")
                    ? "[{\"studentId\":\"B11000001\",\"name\":\"a\"},{\"studentId\":\"B11000002\"}]"
                    : "{\"items\":[{\"id\":7,\"title\":\"x\"}],\"total\":1}";
        });
        assertEquals(List.of("http://s:1/api/students", "http://c:2/api/courses"), asked);
        assertEquals(List.of("B11000001", "B11000002"), s.get(0).values());
        assertEquals(List.of("7"), s.get(1).values());   // 沒有同名欄位時用 id
        String prompt = RelatedValues.prompt(s);
        assertTrue(prompt.contains("studentId (owned by students, GET http://s:1/api/students): B11000001, B11000002"), prompt);
        // 沒有參照別的服務、或沒有服務相依圖時不取
        assertTrue(RelatedValues.sources(g, "courses", urls, u -> "[]").isEmpty());
        assertTrue(RelatedValues.sources(null, "enrollments", urls, u -> "[]").isEmpty());
        assertEquals("", RelatedValues.prompt(List.of()));
    }

    @Test
    void rowsThatAlreadyFailedAreNotCounted() {
        Localization.Row bad = new Localization.Row("gateway", "1", "GET /a", true);
        assertTrue(Localization.analyze(Map.of("gateway", List.of(bad)), Map.of("gateway", List.of(bad)), Map.of()).isEmpty());
        assertEquals("none", Localization.overall(List.of()));
    }

    @Test
    void karatePathExpressionsBecomeTemplates() {
        assertEquals("/api/courses/{x}/enrollments", Localization.literal("'/api/courses/' + latgaRefId + '/enrollments'"));
        assertEquals("/api/students/B1", Localization.literal("'/api/students/B1'"));
    }

    @Test
    void operationsUseOdgLabels() {
        assertEquals(Set.of("POST /api/students", "GET /api/students/{studentId}", "DELETE /api/students/{studentId}"),
                MicroTargets.operations(STUDENTS));
    }
}
