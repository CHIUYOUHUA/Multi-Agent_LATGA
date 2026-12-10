package Karate;

import Karate.tools.*;
import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 實跑購物車 API 找到的系統錯誤：預期只來自 Swagger 和規則表，不能互相矛盾，也不能因為資料狀態被改掉。 */
class RunFindingsFixesTest {

    private static ParamConstraint string(String name, Integer minLength, String pattern) {
        return new ParamConstraint(name, "body", false, "string", new ArrayList<>(), null, null, minLength, null, pattern);
    }

    @Test
    void emptyStringMustMeetMinLengthEvenWhenOptional() {
        ParamConstraint p = string("tags", 1, null);
        assertNotNull(p.validate(""), "有送出的空字串要符合長度下限");
        assertNull(p.validate(SpecialValues.MISSING), "不帶欄位是選填可以省略的");
        assertNull(string("note", null, null).validate(""), "沒有長度下限的空字串是合法的");
    }

    @Test
    void theSameRowCannotBeBothAcceptedAndRejected() {
        String swagger = """
                {"openapi":"3.0.0","paths":{"/things":{"post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object",
                  "properties":{"labels":{"type":"array","items":{"type":"string","minLength":1}}}}}}},"responses":{"201":{"description":"ok"}}}}}}
                """;
        SwaggerSpec.Endpoint ep = SwaggerSpec.parse(swagger).endpoint("POST /things");
        assertFalse(ParamRowValidator.check(ep, TestRow.POSITIVE, Map.of("labels", ""), "", "llm", false, false).accepted(),
                "違反長度下限的值不能當正向");
        assertTrue(ParamRowValidator.check(ep, TestRow.NEG_4XX, Map.of("labels", ""), "", "program", false, false).accepted());
    }

    @Test
    void normalValueFollowsTheFieldMeaningWhenThePatternAllowsIt() {
        assertEquals("0912345678", ParamCandidateFinder.typical(string("customer.phone", null, "^[0-9+\\-]{6,20}$")));
        // 放不進 pattern 就用程式試出來的，不能違反約束
        ParamConstraint strict = string("phone", null, "^\\+[0-9]{8}$");
        assertNull(strict.validate(ParamCandidateFinder.typical(strict)));
    }

    /** /items 列出 id 1、2；PUT 只有存在的 id 才看 body；/cart 的 1 號庫存不足回 409，不存在回 404。 */
    private static HttpServer server() throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/items", x -> {
            String[] parts = x.getRequestURI().getPath().split("/");
            String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (parts.length == 2) { reply(x, 200, "[{\"id\":1},{\"id\":2}]"); return; }
            if (!parts[2].equals("1") && !parts[2].equals("2")) { reply(x, 404, "{}"); return; }
            if (x.getRequestMethod().equals("GET")) { reply(x, 200, "{\"id\":" + parts[2] + ",\"name\":\"n\"}"); return; }
            reply(x, body.trim().startsWith("{") && body.contains("\"name\":\"") ? 200 : 400, "{}");
        });
        s.createContext("/cart", x -> {
            String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            int status = body.contains("\"quantity\":0") ? 400 : body.matches(".*\"productId\":1\\b.*") ? 409 : body.matches(".*\"productId\":2\\b.*") ? 201 : 404;
            reply(x, status, "{}");
        });
        s.start();
        return s;
    }

    private static void reply(HttpExchange x, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.sendResponseHeaders(status, b.length);
        x.getResponseBody().write(b);
        x.close();
    }

    private static final String SWAGGER = """
            {"openapi":"3.0.0","paths":{
              "/items":{"get":{"responses":{"200":{"description":"ok"}}}},
              "/items/{id}":{"parameters":[{"name":"id","in":"path","required":true,"schema":{"type":"integer","minimum":1}}],
                "get":{"responses":{"200":{"description":"ok"}}},
                "put":{"requestBody":{"content":{"application/json":{"schema":{"type":"object","required":["name"],
                  "properties":{"name":{"type":"string","minLength":1}}}}}},"responses":{"200":{"description":"ok"},"404":{"description":"no"}}}},
              "/cart":{"post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object","required":["productId","quantity"],
                  "properties":{"productId":{"type":"integer","minimum":1},"quantity":{"type":"integer","minimum":1,"maximum":99}}}}}},
                  "responses":{"201":{"description":"ok"},"404":{"description":"no"},"409":{"description":"no stock"}}}}}}
            """;

    @Test
    void shapeRowsUseAResourceThatExists() throws Exception {
        HttpServer s = server();
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort();
            ParamTable table = new ParamAgent(null).generate(SWAGGER, new SwaggerConstraintAnalyzer().decideStrategies(SWAGGER), "", "", null);
            ParamHttpVerifier.Report report = new ParamHttpVerifier(SwaggerSpec.parse(SWAGGER), base).verify(table);
            List<TestRow> shapes = report.table.find("PUT /items/{id}", TestRow.NEG_4XX).stream()
                    .filter(r -> r.values().containsKey(SpecialValues.BODY)).toList();
            assertFalse(shapes.isEmpty(), report.table.summary());
            for (TestRow r : shapes)
                assertTrue(List.of("1", "2").contains(r.values().get("id")), "不存在的 id 可能只是因為 404 才被拒絕：" + r.values());
        } finally {
            s.stop(0);
        }
    }

    @Test
    void onlyRealNotFoundChangesTheExpectationOfAnId() throws Exception {
        HttpServer s = server();
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort();
            ParamTable table = new ParamTable();
            table.add(new TestRow("POST /cart", TestRow.POSITIVE, Map.of("productId", "2", "quantity", "50"), "", "program", false));
            table.add(new TestRow("POST /cart", TestRow.POSITIVE, Map.of("productId", "1", "quantity", "50"), "", "program", false));
            table.add(new TestRow("POST /cart", TestRow.POSITIVE, Map.of("productId", "999", "quantity", "50"), "", "program", false));
            ParamHttpVerifier.Report report = new ParamHttpVerifier(SwaggerSpec.parse(SWAGGER), base).verify(table);

            assertTrue(report.table.find("POST /cart", TestRow.POSITIVE).stream().anyMatch(r -> "1".equals(r.values().get("productId"))),
                    "409 是資料狀態，預期不能改：" + report.table.rows());
            assertTrue(report.table.find("POST /cart", TestRow.NEG_4XX).stream().noneMatch(r -> "1".equals(r.values().get("productId"))), report.table.rows().toString());
            assertTrue(report.dataState.stream().anyMatch(m -> m.contains("409")), "Swagger 有宣告 409：" + report.dataState);
            assertTrue(report.specMismatches.stream().noneMatch(m -> m.contains("409")), report.specMismatches.toString());
            assertTrue(report.table.find("POST /cart", TestRow.NEG_4XX).stream()
                    .anyMatch(r -> "999".equals(r.values().get("productId")) && r.violated().contains("資源不存在")), report.table.rows().toString());
        } finally {
            s.stop(0);
        }
    }

    /**
     * MBCC：只有在 size=M 時，不合法的 color 才會被接受（API 的錯）。BCC 的基準列是 size=S，測不到；
     * MBCC 的第 2 個基準列換成 size=M，同一個不合法的 color 再套一次就測到了。
     */
    @Test
    void mbccSecondBaseFindsWhatBccMisses() throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/items", x -> {
            String q = x.getRequestURI().getQuery() == null ? "" : x.getRequestURI().getQuery();
            boolean colorOk = q.matches(".*color=(red|blue|green)(&.*|$)"), sizeOk = q.matches(".*size=(S|M)(&.*|$)");
            boolean bug = q.contains("size=M") && !colorOk;
            reply(x, (colorOk && sizeOk) || bug ? 200 : 400, "[]");
        });
        s.start();
        try {
            String swagger = """
                    {"openapi":"3.0.0","paths":{"/items":{"get":{"parameters":[
                      {"name":"color","in":"query","required":true,"schema":{"type":"string","enum":["red","blue","green"]}},
                      {"name":"size","in":"query","required":true,"schema":{"type":"string","enum":["S","M"]}}],
                      "responses":{"200":{"description":"ok"},"400":{"description":"bad"}}}}}}
                    """;
            String base = "http://127.0.0.1:" + s.getAddress().getPort();
            Map<Combinations.Mode, ParamHttpVerifier.Report> reports = new java.util.EnumMap<>(Combinations.Mode.class);
            for (Combinations.Mode mode : List.of(Combinations.Mode.BCC, Combinations.Mode.MBCC)) {
                ParamTable table = new ParamAgent(null).generate(swagger, new SwaggerConstraintAnalyzer().decideStrategies(swagger), "", "", null);
                ParamHttpVerifier v = new ParamHttpVerifier(SwaggerSpec.parse(swagger), base);
                v.setCombination(mode);
                reports.put(mode, v.verify(table));
            }
            java.util.function.Predicate<String> sizeMBug = m -> m.contains("size=M") && m.contains("color=notInEnumValue");
            ParamHttpVerifier.Report bcc = reports.get(Combinations.Mode.BCC), mbcc = reports.get(Combinations.Mode.MBCC);
            assertTrue(bcc.mbccBases.isEmpty());
            assertTrue(bcc.apiSuspects.stream().noneMatch(sizeMBug), bcc.apiSuspects.toString());
            assertEquals(1, mbcc.mbccBases.size(), mbcc.unresolved.toString());
            assertTrue(mbcc.apiSuspects.stream().anyMatch(sizeMBug), mbcc.apiSuspects + " / " + mbcc.table.rows());
            assertTrue(mbcc.table.size() > bcc.table.size(), "MBCC 的列比較多");
        } finally {
            s.stop(0);
        }
    }

    /** 路徑參數的值寫在 Swagger 的 enum 裡卻被拒絕：是 API 和 Swagger 不一致，不能改成「資源不存在」。 */
    @Test
    void enumPathValueRejectedIsASpecMismatch() throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/years", x -> reply(x, x.getRequestURI().getPath().endsWith("/2023") ? 200 : 400, "{}"));
        s.start();
        try {
            String swagger = """
                    {"openapi":"3.0.0","paths":{"/years/{year}":{"get":{"parameters":[{"name":"year","in":"path","required":true,
                      "schema":{"type":"integer","enum":[2023,202]}}],"responses":{"200":{"description":"ok"}}}}}}
                    """;
            ParamTable table = new ParamTable();
            table.add(new TestRow("GET /years/{year}", TestRow.POSITIVE, Map.of("year", "2023"), "", "program", false));
            table.add(new TestRow("GET /years/{year}", TestRow.POSITIVE, Map.of("year", "202"), "", "program", false));
            ParamHttpVerifier.Report report = new ParamHttpVerifier(SwaggerSpec.parse(swagger), "http://127.0.0.1:" + s.getAddress().getPort()).verify(table);

            assertTrue(report.table.find("GET /years/{year}", TestRow.POSITIVE).stream().anyMatch(r -> "202".equals(r.values().get("year"))),
                    report.table.rows().toString());
            assertTrue(report.table.find("GET /years/{year}", TestRow.NEG_4XX).stream().noneMatch(r -> "202".equals(r.values().get("year"))),
                    report.table.rows().toString());
            assertTrue(report.specMismatches.stream().anyMatch(m -> m.contains("202")), report.specMismatches.toString());
        } finally {
            s.stop(0);
        }
    }

    /**
     * B 線 Agent 開著時，基準列也要先給程式修：Agent 選了不存在的 id（50）而且數量超過庫存，
     * 程式換真實 id、數量改下邊界就能成功，不需要呼叫 Agent；程式修不好才交給 Agent。
     */
    @Test
    void programRepairsTheBaseRowBeforeTheAgent() throws Exception {
        String swagger = """
                {"openapi":"3.0.0","paths":{
                  "/items":{"get":{"responses":{"200":{"description":"ok"}}}},
                  "/buy":{"post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object","required":["itemId","quantity"],
                    "properties":{"itemId":{"type":"integer","minimum":1},"quantity":{"type":"integer","minimum":1,"maximum":99}}}}}},
                    "responses":{"201":{"description":"ok"},"404":{"description":"no"},"409":{"description":"no stock"}}}}}}
                """;
        HttpServer s = server();
        s.createContext("/buy", x -> {
            String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (!body.matches(".*\"itemId\":[12]\\b.*")) { reply(x, 404, "{}"); return; }
            reply(x, body.matches(".*\"quantity\":[1-5]\\b.*") ? 201 : 409, "{}");
        });
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort();
            ParamTable table = new ParamTable();
            table.add(new TestRow("POST /buy", TestRow.POSITIVE, Map.of("itemId", "50", "quantity", "50"), "", "agent", false));
            List<String> agentCalls = new ArrayList<>();
            ParamHttpVerifier verifier = new ParamHttpVerifier(SwaggerSpec.parse(swagger), base);
            verifier.setBaseRepair((ep, start, status, response) -> { agentCalls.add(ep.key + " " + status); return null; });
            ParamHttpVerifier.Report report = verifier.verify(table);
            assertTrue(report.bases.containsKey("POST /buy"), report.unresolved.toString());
            assertEquals("1", report.bases.get("POST /buy").get("quantity"));
            assertTrue(List.of("1", "2").contains(report.bases.get("POST /buy").get("itemId")), report.bases.toString());
            assertEquals(List.of(), agentCalls, "程式修得好就不交給 Agent");

            // 程式也修不好（沒有任何組合會成功）才交給 Agent，Agent 的結果照樣採用
            s.removeContext("/buy");
            s.createContext("/buy", x -> { x.getRequestBody().readAllBytes(); reply(x, 404, "{}"); });
            ParamHttpVerifier second = new ParamHttpVerifier(SwaggerSpec.parse(swagger), base);
            second.setBaseRepair((ep, start, status, response) -> { agentCalls.add(ep.key + " " + status); return null; });
            ParamHttpVerifier.Report failed = second.verify(table);
            assertEquals(List.of("POST /buy 404"), agentCalls);
            assertTrue(failed.unresolved.stream().anyMatch(u -> u.contains("找不到會成功")), failed.unresolved.toString());
        } finally {
            s.stop(0);
        }
    }

    /** Swagger 沒寫「結束日要晚於開始日」：同一天被拒絕，程式換成列表 API 回傳過的日期就成功，不用交給 Agent。 */
    @Test
    void programFixesARuleTheSwaggerDoesNotStateBeforeTheAgent() throws Exception {
        String swagger = """
                {"openapi":"3.0.0","paths":{
                  "/terms":{"get":{"responses":{"200":{"description":"ok"}}},
                    "post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object","required":["startDate","endDate"],
                      "properties":{"code":{"type":"string"},"title":{"type":"string"},"room":{"type":"string"},
                        "startDate":{"type":"string","format":"date"},"endDate":{"type":"string","format":"date"}}}}}},
                      "responses":{"201":{"description":"ok"},"400":{"description":"bad"}}}}}}
                """;
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/terms", x -> {
            String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            // 每個欄位都有 3 個真實值：只換 code、title、room 的話次數會先用完，輪不到 startDate
            if (x.getRequestMethod().equals("GET")) {
                StringBuilder list = new StringBuilder("[");
                for (int i = 1; i <= 3; i++)
                    list.append(i > 1 ? "," : "").append("{\"id\":").append(i).append(",\"code\":\"C").append(i).append("\",\"title\":\"T").append(i)
                            .append("\",\"room\":\"R").append(i).append("\",\"startDate\":\"2026-0").append(i).append("-01\",\"endDate\":\"2026-0").append(i + 3).append("-30\"}");
                reply(x, 200, list.append("]").toString());
                return;
            }
            java.util.regex.Matcher a = java.util.regex.Pattern.compile("\"startDate\":\"([^\"]+)\"").matcher(body);
            java.util.regex.Matcher b = java.util.regex.Pattern.compile("\"endDate\":\"([^\"]+)\"").matcher(body);
            reply(x, a.find() && b.find() && b.group(1).compareTo(a.group(1)) > 0 ? 201 : 400, "{}");
        });
        s.start();
        try {
            ParamHttpVerifier verifier = new ParamHttpVerifier(SwaggerSpec.parse(swagger), "http://127.0.0.1:" + s.getAddress().getPort());
            List<String> agentCalls = new ArrayList<>();
            verifier.setBaseRepair((ep, start, status, response) -> { agentCalls.add(ep.key); return null; });
            ParamTable table = new ParamTable();
            table.add(new TestRow("POST /terms", TestRow.POSITIVE, Map.of("code", "X", "title", "Y", "room", "Z",
                    "startDate", "2026-11-18", "endDate", "2026-11-18"), "", "agent", false));
            ParamHttpVerifier.Report report = verifier.verify(table);
            Map<String, String> base = report.bases.get("POST /terms");
            assertNotNull(base, report.unresolved.toString());
            assertTrue(base.get("endDate").compareTo(base.get("startDate")) > 0, base.toString());
            assertEquals(List.of(), agentCalls);
        } finally {
            s.stop(0);
        }
    }

    @Test
    void baseIsFoundWhenSeveralParamsMustChangeTogether() throws Exception {
        String swagger = """
                {"openapi":"3.0.0","paths":{
                  "/items":{"get":{"responses":{"200":{"description":"ok"}}}},
                  "/buy":{"post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object","required":["itemId","quantity"],
                    "properties":{"itemId":{"type":"integer","minimum":1},"quantity":{"type":"integer","minimum":1,"maximum":99}}}}}},
                    "responses":{"201":{"description":"ok"},"404":{"description":"no"},"409":{"description":"no stock"}}}}}}
                """;
        HttpServer s = server();
        s.createContext("/buy", x -> {
            String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (!body.matches(".*\"itemId\":[12]\\b.*")) { reply(x, 404, "{}"); return; }
            reply(x, body.matches(".*\"quantity\":[1-5]\\b.*") ? 201 : 409, "{}");
        });
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort();
            ParamTable table = new ParamTable();
            table.add(new TestRow("POST /buy", TestRow.POSITIVE, Map.of("itemId", "50", "quantity", "50"), "", "program", false));
            ParamHttpVerifier.Report report = new ParamHttpVerifier(SwaggerSpec.parse(swagger), base).verify(table);
            assertTrue(report.table.find("POST /buy", TestRow.POSITIVE).stream()
                    .anyMatch(r -> "observed".equals(r.source()) && List.of("1", "2").contains(r.values().get("itemId")) && "1".equals(r.values().get("quantity"))), report.table.rows().toString());
            assertTrue(report.unresolved.stream().noneMatch(u -> u.contains("找不到會成功")), report.unresolved.toString());
        } finally {
            s.stop(0);
        }
    }

    @Test
    void rowsThatBecomeTheSameAreCountedOnce() throws Exception {
        HttpServer s = server();
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort();
            ParamTable table = new ParamTable();
            table.add(new TestRow("POST /cart", TestRow.POSITIVE, Map.of("productId", "2", "quantity", "50"), "", "program", false));
            // 兩個來源測同一個違規值，其他欄位不同：都會換成基準值，變成同一列
            table.add(new TestRow("POST /cart", TestRow.NEG_4XX, Map.of("productId", "2", "quantity", "0"), "quantity: 太小", "program", false));
            table.add(new TestRow("POST /cart", TestRow.NEG_4XX, Map.of("productId", "1", "quantity", "0"), "quantity: 太小", "llm", false));
            // 只看重複的列：用 BCC，組合不會多出別的列
            ParamHttpVerifier verifier = new ParamHttpVerifier(SwaggerSpec.parse(SWAGGER), base);
            verifier.setCombination(Combinations.Mode.BCC);
            ParamHttpVerifier.Report report = verifier.verify(table);
            assertEquals(1, report.duplicateRows, report.table.rows().toString());
            assertEquals(1, report.table.find("POST /cart", TestRow.NEG_4XX).size(), report.table.rows().toString());
        } finally {
            s.stop(0);
        }
    }

    @Test
    void valuesFromTheParamTableAreNotCleanedAway() {
        String script = "Feature: t\n\n  Scenario Outline: x\n    Given path '/a'\n    And request reqBody\n    When method post\n"
                + "    Then match [400] contains responseStatus\n    Examples:\n      | reqBody! |\n      | {} |\n";
        assertTrue(ScenarioCleaner.cleanExamplesValues(script, false).contains("| {} |"), "空物件是物件規則要測的");
        assertFalse(ScenarioCleaner.cleanExamplesValues(script, true).contains("| {} |"), "LLM 的值還是要清");
    }

    private static final String JUDGE_SWAGGER = """
            {"openapi":"3.0.0","paths":{"/notes":{"post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object","required":["title"],
              "properties":{"title":{"type":"string","minLength":1,"maxLength":10}}}}}},"responses":{"201":{"description":"ok"},"400":{"description":"bad"}}}}}}
            """;

    @Test
    void onlyValuesSwaggerDoesNotForbidAreRelaxed() {
        SwaggerSpec.Endpoint ep = SwaggerSpec.parse(JUDGE_SWAGGER).endpoint("POST /notes");
        String why = "title: " + ParamCandidateFinder.TO_JUDGE + "，異常值";
        assertEquals(TestRow.JUDGE, ParamRowValidator.check(ep, TestRow.NEG_4XX, Map.of("title", "x OR 1=1"), why, "program", false, false).row().cls(),
                "沒有違反 Swagger，只是規則假設會被拒絕");
        // 違反 Swagger 明確約束的值，就算寫了待判斷也必須預期拒絕
        for (String explicit : List.of("", "aaaaaaaaaaa", SpecialValues.MISSING, SpecialValues.NULL))
            assertEquals(TestRow.NEG_4XX, ParamRowValidator.check(ep, TestRow.NEG_4XX, Map.of("title", explicit), why, "program", false, false).row().cls(), explicit);
        assertFalse(ParamRowValidator.check(ep, TestRow.NEG_4XX, Map.of("title", "x OR 1=1"), why, "llm", false, false).accepted(), "只有程式能標待判斷");
    }

    /** title 含 boom 回 500、含 ok 回 201、其他回 400；符合長度以外的都回 400。 */
    private static HttpServer judgeServer() throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/notes", x -> {
            String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            reply(x, body.contains("boom") ? 500 : body.contains("ok") ? 201 : 400, "{}");
        });
        s.start();
        return s;
    }

    @Test
    void toJudgeRowsAreListedAndOnlyA5xxIsAnError() throws Exception {
        HttpServer s = judgeServer();
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort();
            String why = "title: " + ParamCandidateFinder.TO_JUDGE + "，異常值";
            ParamTable table = new ParamTable();
            table.add(new TestRow("POST /notes", TestRow.POSITIVE, Map.of("title", "ok"), "", "program", false));
            table.add(new TestRow("POST /notes", TestRow.JUDGE, Map.of("title", "okay"), why, "program", false));
            table.add(new TestRow("POST /notes", TestRow.JUDGE, Map.of("title", "no"), why, "program", false));
            table.add(new TestRow("POST /notes", TestRow.JUDGE, Map.of("title", "boom"), why, "program", false));
            table.add(new TestRow("POST /notes", TestRow.NEG_4XX, Map.of("title", "okokokokokok"), "title: 太長", "program", false));
            SwaggerSpec spec = SwaggerSpec.parse(JUDGE_SWAGGER);
            // 只看要人判斷的列：用 BCC，組合不會多出規則表的其他合法值
            ParamHttpVerifier judgeVerifier = new ParamHttpVerifier(spec, base);
            judgeVerifier.setCombination(Combinations.Mode.BCC);
            ParamHttpVerifier.Report report = judgeVerifier.verify(table);

            assertEquals(3, report.table.find("POST /notes", TestRow.JUDGE).size(), "預期不依回應改變：" + report.table.rows());
            assertEquals(2, report.needsJudgement.size(), report.needsJudgement.toString());
            assertTrue(report.apiBugs.stream().anyMatch(b -> b.contains("boom")), report.apiBugs.toString());
            assertTrue(report.apiSuspects.stream().anyMatch(b -> b.contains("okokokokokok")), "明確違規卻被接受還是問題：" + report.apiSuspects);

            String script = SkeletonMerger.merge("Feature: t\n\n  Background:\n    * url '" + base + "'\n", report.table, spec).content;
            assertTrue(script.contains("Then " + StatusSets.NOT_5XX_ASSERT), script);
            String cleaned = new KarateScriptFixer().fixFormatOnly(ScenarioCleaner.splitMixedStatusAssertions(script)).getFixedContent();
            assertTrue(cleaned.contains(StatusSets.NOT_5XX_ASSERT), "清理不能改掉這個斷言：" + cleaned);
            KarateExecutor.ExecutionResult run = new KarateExecutor(KarateExecutor.ExecutorConfig.realRun()
                    .executeTimeoutSeconds(30).connectTimeoutMs(2000).readTimeoutMs(3000))
                    .executeTest(cleaned, "judge", KarateExecutor.TestMode.EXECUTE);
            List<String> failed = run.getScenarioRecords().stream().filter(r -> !r.isPassed() && !r.isSkipped()).map(r -> String.valueOf(r.getExampleData())).sorted().toList();
            assertEquals(2, failed.size(), "只有 5xx 和明確違規被接受會失敗：" + failed + "\n" + cleaned);
            assertTrue(failed.get(0).contains("boom") && failed.get(1).contains("okokokokokok"), failed.toString());
        } finally {
            s.stop(0);
        }
    }

    @Test
    void only409DeclaredBySwaggerIsDataState() throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/a", x -> reply(x, 409, "{}"));
        s.createContext("/b", x -> reply(x, 409, "{}"));
        s.createContext("/c", x -> reply(x, 400, "{}"));
        s.start();
        String swagger = """
                {"openapi":"3.0.0","paths":{
                  "/a":{"post":{"responses":{"200":{"description":"ok"},"409":{"description":"conflict"}}}},
                  "/b":{"post":{"responses":{"200":{"description":"ok"}}}},
                  "/c":{"post":{"responses":{"200":{"description":"ok"},"409":{"description":"conflict"}}}}}}
                """;
        try {
            SwaggerSpec spec = SwaggerSpec.parse(swagger);
            String script = "Feature: t\n\n  Background:\n    * url 'http://127.0.0.1:" + s.getAddress().getPort() + "'\n\n"
                    + "  Scenario: a\n    Given path '/a'\n    When method post\n    Then match [200, 201, 202, 204] contains responseStatus\n\n"
                    + "  Scenario: b\n    Given path '/b'\n    When method post\n    Then match [200, 201, 202, 204] contains responseStatus\n\n"
                    + "  Scenario: c\n    Given path '/c'\n    When method post\n    Then match [200, 201, 202, 204] contains responseStatus\n";
            KarateExecutor.ExecutionResult run = new KarateExecutor(KarateExecutor.ExecutorConfig.realRun()
                    .executeTimeoutSeconds(30).connectTimeoutMs(2000).readTimeoutMs(3000))
                    .executeTest(script, "state", KarateExecutor.TestMode.EXECUTE);
            assertEquals(3, run.getScenariosFailed(), "測試保留，預期不變");
            List<String> names = run.getScenarioRecords().stream().filter(r -> ScriptStatusRepair.isDataState(r, spec)).map(KarateExecutor.ScenarioRecord::getName).toList();
            assertEquals(List.of("a"), names, "沒宣告的 409 和其他狀態碼都不算");
            ScriptStatusRepair.Result r = ScriptStatusRepair.repair(script, run.getScenarioRecords(), spec);
            assertFalse(r.changed());
            assertTrue(r.unresolved.stream().anyMatch(u -> u.startsWith("a ") && u.contains("資料狀態")), r.unresolved.toString());
            assertTrue(r.unresolved.stream().noneMatch(u -> u.startsWith("b ") && u.contains("資料狀態")), r.unresolved.toString());
        } finally {
            s.stop(0);
        }
    }

    @Test
    void redeclaringAnExistingParamSaysSoWhenUnconfirmed() throws Exception {
        HttpServer s = server();
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort();
            ParamTable table = new ParamTable();
            table.add(new TestRow("POST /cart", TestRow.POSITIVE, Map.of("productId", "2", "quantity", "50"), "", "program", false));
            ParamConstraint again = new ParamConstraint("quantity", "body", false, "integer", new ArrayList<>(), 2.0, 5.0, null, null, null);
            table.declare(new DeclaredParam("POST /cart", again, null, "猜的"));
            ParamHttpVerifier.Report report = new ParamHttpVerifier(SwaggerSpec.parse(SWAGGER), base).verify(table);
            assertTrue(report.paramsUnconfirmed.stream().anyMatch(u -> u.contains("Swagger 已有這個參數")), report.paramsUnconfirmed.toString());
        } finally {
            s.stop(0);
        }
    }
}
