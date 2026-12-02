package Karate;

import Karate.tools.*;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 參數之間的大小關係：① 說明文字、② 命名規則、③ Agent，以及用真實請求確認。 */
class ParamDependenciesTest {

    private static final String SWAGGER = """
            {"openapi":"3.0.0","servers":[{"url":"http://placeholder"}],"paths":{
              "/courses":{"post":{"requestBody":{"content":{"application/json":{"schema":{"$ref":"#/components/schemas/CourseInput"}}}},
                "responses":{"201":{"description":"ok"},"400":{"description":"bad"}}}},
              "/students":{"get":{"parameters":[
                  {"name":"minCredits","in":"query","description":"最少學分，不能大於 maxCredits","schema":{"type":"integer","minimum":0,"maximum":30}},
                  {"name":"maxCredits","in":"query","description":"最多學分","schema":{"type":"integer","minimum":0,"maximum":30}},
                  {"name":"pageSize","in":"query","schema":{"type":"integer","minimum":1,"maximum":50}},
                  {"name":"size","in":"query","description":"和 pageSize 一樣","schema":{"type":"integer","minimum":1,"maximum":50}}],
                "responses":{"200":{"description":"ok"},"400":{"description":"bad"}}}},
              "/items":{"get":{"parameters":[
                  {"name":"priceMin","in":"query","schema":{"type":"number","minimum":0}},
                  {"name":"priceMax","in":"query","schema":{"type":"number","minimum":0}},
                  {"name":"nameFrom","in":"query","schema":{"type":"string"}},
                  {"name":"nameTo","in":"query","schema":{"type":"string"}}],
                "responses":{"200":{"description":"ok"}}}}},
              "components":{"schemas":{
                "CourseInput":{"type":"object","description":"endDate 必須晚於 startDate","required":["title","startDate","endDate","schedule"],
                  "properties":{"title":{"type":"string","minLength":1,"maxLength":20},
                    "startDate":{"type":"string","format":"date"},"endDate":{"type":"string","format":"date"},
                    "schedule":{"type":"array","items":{"$ref":"#/components/schemas/Slot"}}}},
                "Slot":{"type":"object","description":"endPeriod must not be less than startPeriod.","required":["startPeriod","endPeriod"],
                  "properties":{"startPeriod":{"type":"integer","minimum":1,"maximum":10},"endPeriod":{"type":"integer","minimum":1,"maximum":10}}}}}}
            """;

    private static ParamDependencies.Dependency dep(List<ParamDependencies.Dependency> deps, String endpoint, String low) {
        return deps.stream().filter(d -> d.endpointKey().equals(endpoint) && d.low().equals(low)).findFirst().orElse(null);
    }

    @Test
    void findsRelationsFromFieldObjectAndNames() {
        List<ParamDependencies.Dependency> deps = ParamDependencies.find(SwaggerSpec.parse(SWAGGER));

        ParamDependencies.Dependency credits = dep(deps, "GET /students", "minCredits");
        assertNotNull(credits, deps.toString());
        assertEquals("maxCredits", credits.high());
        assertEquals(Boolean.FALSE, credits.strict(), "不能大於 = 可以相等");
        assertEquals(ParamDependencies.Source.DESCRIPTION, credits.source());

        ParamDependencies.Dependency dates = dep(deps, "POST /courses", "startDate");
        assertNotNull(dates, deps.toString());
        assertEquals("endDate", dates.high());
        assertEquals(Boolean.TRUE, dates.strict(), "必須晚於 = 不能相等");

        ParamDependencies.Dependency periods = dep(deps, "POST /courses", "schedule[].startPeriod");
        assertNotNull(periods, "陣列元素的物件說明也要掃：" + deps);
        assertEquals("schedule[].endPeriod", periods.high());
        assertEquals(Boolean.FALSE, periods.strict(), "must not be less than = 可以相等");

        ParamDependencies.Dependency price = dep(deps, "GET /items", "priceMin");
        assertNotNull(price, deps.toString());
        assertEquals(ParamDependencies.Source.NAMING, price.source());
        assertNull(price.strict(), "只靠命名不知道能不能相等");

        assertNull(dep(deps, "GET /items", "nameFrom"), "一般文字不能比大小");
        assertTrue(deps.stream().noneMatch(d -> d.low().equals("pageSize") || d.high().equals("pageSize")),
                "提到另一個欄位但沒有大小句型、名稱也不成對，不算依賴：" + deps);
    }

    @Test
    void enumMentionsAreReportedAsRequiresCandidatesOnly() {
        String swagger = """
                {"openapi":"3.0.0","paths":{"/e":{"put":{"requestBody":{"content":{"application/json":{"schema":{"type":"object","properties":{
                  "status":{"type":"string","enum":["enrolled","completed"]},
                  "score":{"type":"integer","minimum":0,"maximum":100,"description":"status 是 completed 時才能填"}}}}}},
                  "responses":{"200":{"description":"ok"}}}}}}
                """;
        SwaggerSpec spec = SwaggerSpec.parse(swagger);
        List<String> c = ParamDependencies.requiresCandidates(spec.endpoint("PUT /e"));
        assertEquals(1, c.size(), c.toString());
        assertTrue(c.get(0).contains("score 可能要求 status = completed"), c.toString());
        assertEquals(List.of(), ParamDependencies.find(spec), "Requires 不是大小關係，不產生依賴列");
    }

    @Test
    void phraseAfterTheOtherFieldDoesNotFlipTheDirection() {
        String swagger = """
                {"openapi":"3.0.0","paths":{"/p":{"get":{"parameters":[
                  {"name":"minPrice","in":"query","description":"must be less than or equal to maxPrice, and greater than 0","schema":{"type":"number"}},
                  {"name":"maxPrice","in":"query","schema":{"type":"number"}}],"responses":{"200":{"description":"ok"}}}}}}
                """;
        List<ParamDependencies.Dependency> deps = ParamDependencies.find(SwaggerSpec.parse(swagger));
        assertEquals(1, deps.size(), deps.toString());
        assertEquals("minPrice", deps.get(0).low());
        assertEquals(Boolean.FALSE, deps.get(0).strict());
    }

    @Test
    void agentProposalsAreCheckedBeforeUse() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER);
        SwaggerSpec.Endpoint ep = spec.endpoint("GET /students");
        List<String> rejected = new java.util.ArrayList<>();
        List<ParamDependencies.Dependency> got = ParamDependencies.fromAgent(ep,
                List.of("pageSize <= size", "ghost < size", "minCredits <= maxCredits", "pageSize requires size"),
                ParamDependencies.find(ep), rejected);
        assertEquals(1, got.size(), got + " " + rejected);
        assertEquals("pageSize", got.get(0).low());
        assertEquals(ParamDependencies.Source.AGENT, got.get(0).source());
        assertEquals(2, rejected.size(), rejected.toString());
    }

    @Test
    void dependencyAgentIsAskedOnlyWhereAComparisonIsPossible() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER);
        List<String> requests = new java.util.ArrayList<>();
        Karate.agent.DependencyAgent agent = new Karate.agent.DependencyAgent(request -> {
            requests.add(request);
            return request.contains("GET /students")
                    ? "好的：{\"dependencies\":[\"pageSize <= size\", \"minCredits <= maxCredits\", \"ghost < size\"]}"
                    : "{\"dependencies\":[]}";
        });
        Karate.agent.DependencyAgent.Result r = agent.propose(spec);
        // /courses（兩組日期和節次）、/students、/items 有兩個以上可以比大小的欄位
        assertEquals(3, r.asked(), requests.toString());
        assertTrue(requests.stream().anyMatch(q -> q.contains("最少學分，不能大於 maxCredits")), "欄位說明要給 Agent：" + requests);
        assertTrue(requests.stream().anyMatch(q -> q.contains("endDate 必須晚於 startDate")), "物件說明要給 Agent：" + requests);
        assertEquals(1, r.accepted().size(), "已經有說明文字的 minCredits 不重複、不存在的欄位不收：" + r);
        assertEquals("pageSize", r.accepted().get(0).low());
        assertEquals(1, r.rejected().size(), r.rejected().toString());
    }

    @Test
    void rowsAreAdjustedSoOnlyTheTestedValueChanges() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER);
        SwaggerSpec.Endpoint ep = spec.endpoint("POST /courses");
        List<ParamDependencies.Dependency> deps = ParamDependencies.find(spec);
        String today = ParamCandidateFinder.typical(ep.param("startDate"));
        // 基準列：兩邊都是典型值（今天），大的一邊改成多一天
        Map<String, String> base = ParamDependencies.adjust(ep, deps, Map.of("title", "a", "startDate", today, "endDate", today), null);
        assertEquals(LocalDate.parse(today).plusDays(1).toString(), base.get("endDate"));
        // 測節次的上邊界 10：結束節次跟著調整，不能因為違反關係被拒絕
        Map<String, String> upper = ParamDependencies.adjust(ep, deps, Map.of("schedule[].startPeriod", "10", "schedule[].endPeriod", "6"), "schedule[].startPeriod");
        assertEquals("10", upper.get("schedule[].endPeriod"));
        assertEquals("10", upper.get("schedule[].startPeriod"));
    }

    // ── 真實請求確認 ─────────────────────────────────────────────

    private HttpServer server;
    private String base;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static String field(String text, String name) {
        Matcher m = Pattern.compile("\"" + name + "\"\\s*:\\s*(\"([^\"]*)\"|-?\\d+)").matcher(text);
        return m.find() ? (m.group(2) != null ? m.group(2) : m.group(1)) : null;
    }

    private static String query(String q, String name) {
        Matcher m = Pattern.compile("(?:^|&)" + name + "=([^&]*)").matcher(q == null ? "" : q);
        return m.find() ? m.group(1) : null;
    }

    private void handle(HttpExchange x) throws IOException {
        String path = x.getRequestURI().getPath();
        String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        int status = 404;
        if (path.equals("/courses")) {
            String s = field(body, "startDate"), e = field(body, "endDate"), t = field(body, "title");
            String sp = field(body, "startPeriod"), xp = field(body, "endPeriod");
            try {
                boolean ok = t != null && !t.isEmpty() && t.length() <= 20
                        && LocalDate.parse(e).isAfter(LocalDate.parse(s))
                        && (sp == null || (Integer.parseInt(sp) >= 1 && Integer.parseInt(sp) <= 10 && Integer.parseInt(xp) >= 1
                        && Integer.parseInt(xp) <= 10 && Integer.parseInt(xp) >= Integer.parseInt(sp)));
                status = ok ? 201 : 400;
            } catch (Exception ex) {
                status = 400;
            }
        } else if (path.equals("/students")) {
            String q = x.getRequestURI().getQuery();
            try {
                String min = query(q, "minCredits"), max = query(q, "maxCredits");
                boolean ok = true;
                for (String v : new String[]{min, max}) if (v != null && (Integer.parseInt(v) < 0 || Integer.parseInt(v) > 30)) ok = false;
                // 埋入的錯誤：minCredits 大於 maxCredits 沒有被擋
                status = ok ? 200 : 400;
            } catch (Exception ex) {
                status = 400;
            }
        } else if (path.equals("/items")) {
            status = 200;
        }
        x.sendResponseHeaders(status, -1);
        x.close();
    }

    @Test
    void verifierSendsEqualAndReversedRowsAndJudgesThem() {
        String swagger = SWAGGER.replace("http://placeholder", base);
        SwaggerSpec spec = SwaggerSpec.parse(swagger);
        ParamTable table = new ParamAgent(null).generate(swagger, new SwaggerConstraintAnalyzer().decideStrategies(swagger), "", "", null);
        ParamHttpVerifier.Report report = new ParamHttpVerifier(spec, base).verify(table);

        // 基準列被接受：日期和節次都符合關係
        assertNotNull(report.bases.get("POST /courses"), report.unresolved.toString());

        Map<String, Object> dates = report.dependencies.stream().filter(d -> String.valueOf(d.get("rule")).startsWith("startDate")).findFirst().orElseThrow();
        assertEquals(ParamHttpVerifier.DEP_CONFIRMED, dates.get("status"), dates.toString());
        assertEquals(400, dates.get("equalStatus"), "必須晚於：相等要被拒絕");

        Map<String, Object> periods = report.dependencies.stream().filter(d -> String.valueOf(d.get("rule")).contains("startPeriod")).findFirst().orElseThrow();
        assertEquals(ParamHttpVerifier.DEP_CONFIRMED, periods.get("status"), periods.toString());
        assertEquals(201, periods.get("equalStatus"), "不能小於：相等要接受");

        // 說明有寫、API 沒擋：記成疑似 API 錯誤，預期維持被拒絕
        Map<String, Object> credits = report.dependencies.stream().filter(d -> String.valueOf(d.get("rule")).startsWith("minCredits")).findFirst().orElseThrow();
        assertEquals(ParamHttpVerifier.DEP_SUSPECT, credits.get("status"), credits.toString());
        assertTrue(report.apiSuspects.stream().anyMatch(s -> s.contains("依賴 minCredits")), report.apiSuspects.toString());
        assertTrue(report.table.find("GET /students", TestRow.NEG_4XX).stream().anyMatch(r -> r.violated().contains("反過來大一格")));

        // 只靠命名、API 沒擋：未證實，只檢查非 5xx
        Map<String, Object> price = report.dependencies.stream().filter(d -> String.valueOf(d.get("rule")).startsWith("priceMin")).findFirst().orElseThrow();
        assertEquals(ParamHttpVerifier.DEP_UNCONFIRMED, price.get("status"), price.toString());
        assertTrue(report.table.find("GET /items", TestRow.JUDGE).stream().anyMatch(r -> r.violated().contains("依賴")));

        // BCC 的列不能因為順便違反關係被拒絕：合法的單一值都要被接受
        assertTrue(report.specMismatches.stream().noneMatch(s -> s.contains("/courses")), report.specMismatches.toString());
    }

    @Test
    void courseSelectionSpecFromTheDesktop() throws IOException {
        Path file = Path.of(System.getProperty("user.home"), "Desktop", "桌面", "course-selection-demo", "src", "main", "resources", "static", "openapi.json");
        assumeTrue(Files.exists(file), "沒有選課系統的 Swagger");
        List<ParamDependencies.Dependency> deps = ParamDependencies.find(SwaggerSpec.parse(Files.readString(file)));
        assertTrue(deps.stream().anyMatch(d -> d.low().endsWith("startDate") && Boolean.TRUE.equals(d.strict())), deps.toString());
        assertTrue(deps.stream().anyMatch(d -> d.low().endsWith("startPeriod") && Boolean.FALSE.equals(d.strict())), deps.toString());
        assertTrue(deps.stream().anyMatch(d -> d.low().endsWith("minCredits") && Boolean.FALSE.equals(d.strict())), deps.toString());
        deps.forEach(d -> System.out.println("  依賴：" + d.endpointKey() + " " + d.text() + " " + d.source() + " ← " + d.evidence()));
        assertEquals(5, deps.size(), "選課系統有 3 種依賴，課程的新增和修改都有日期和節次：" + deps);

        Path cart = Path.of(System.getProperty("user.home"), "Desktop", "桌面", "shopping-cart-demo", "src", "main", "resources", "static", "openapi.json");
        if (Files.exists(cart))
            assertEquals(List.of(), ParamDependencies.find(SwaggerSpec.parse(Files.readString(cart))), "購物車沒有同一個請求內的依賴，不能誤報");
    }
}
