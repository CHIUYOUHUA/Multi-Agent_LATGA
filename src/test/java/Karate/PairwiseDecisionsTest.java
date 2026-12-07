package Karate;

import Karate.tools.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 2026-11-28 的決定：組合列被拒絕要拆開、報告比對失敗列和通過列、組合列放中等、已經找到問題的列加 @known-issue。
 * 2026-11-30：方法用 BCC＋依賴，預設改回 BCC，Pairwise 留著當對照組（要明確指定）。
 */
class PairwiseDecisionsTest {

    private static final String SWAGGER = """
            {"openapi":"3.0.0","servers":[{"url":"http://placeholder"}],"paths":{"/items":{"post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object","required":["a","b"],
              "properties":{"a":{"type":"integer","minimum":1,"maximum":10},"b":{"type":"integer","minimum":1,"maximum":10}}}}}},
              "responses":{"201":{"description":"ok"},"400":{"description":"bad"}}}}}}
            """;

    private static final Pattern NUM = Pattern.compile("\"(a|b)\"\\s*:\\s*\"?(\\d+)");

    /** a=10 單獨就被拒絕（單一值的錯誤）；a=1 而且 b=1 才被拒絕（兩個值的組合） */
    private static HttpServer server() throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/items", x -> {
            String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> v = new LinkedHashMap<>();
            Matcher m = NUM.matcher(body);
            while (m.find()) v.put(m.group(1), m.group(2));
            boolean bad = "10".equals(v.get("a")) || ("1".equals(v.get("a")) && "1".equals(v.get("b")));
            x.sendResponseHeaders(bad ? 400 : 201, -1);
            x.close();
        });
        s.start();
        return s;
    }

    @Test
    void rejectedCombinationsAreSplitToFindTheValue() throws Exception {
        HttpServer s = server();
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort();
            ParamTable table = new ParamTable();
            table.add(new TestRow("POST /items", TestRow.POSITIVE, Map.of("a", "5", "b", "5"), "", "program", false));
            ParamHttpVerifier verifier = new ParamHttpVerifier(SwaggerSpec.parse(SWAGGER), base);
            verifier.setCombination(Combinations.Mode.PAIRWISE);    // 對照組，要明確指定
            ParamHttpVerifier.Report report = verifier.verify(table);

            List<Map<String, String>> positives = report.table.find("POST /items", TestRow.POSITIVE).stream().map(TestRow::values).toList();
            assertTrue(positives.stream().anyMatch(r -> !r.get("a").equals("5") && !r.get("b").equals("5")), "Pairwise 會有兩個值都換掉的列：" + positives);
            // 單一值：a=10 單獨重送也被拒絕，記成找到的問題
            assertTrue(report.specMismatches.stream().anyMatch(m -> m.contains("a=10") && m.contains("a 符合")), report.specMismatches.toString());
            // 兩個值：a=1、b=1 單獨都成功，整列記成組合的問題
            assertTrue(report.specMismatches.stream().anyMatch(m -> m.contains("組合：")), report.specMismatches.toString());
            // a=10 和別的值組合的列，原因已經知道是 a=10：不會留下來當成組合的問題（a 換回基準值的那一列已經有了，不重送）
            assertTrue(positives.stream().noneMatch(r -> "10".equals(r.get("a")) && !"5".equals(r.get("b"))), positives.toString());
            assertTrue(report.specMismatches.stream().noneMatch(m -> m.contains("a=10") && m.contains("組合")), report.specMismatches.toString());
        } finally {
            s.stop(0);
        }
    }

    @Test
    void defaultIsBccOneValueChangedPerRow() throws Exception {
        HttpServer s = server();
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort();
            ParamTable table = new ParamTable();
            table.add(new TestRow("POST /items", TestRow.POSITIVE, Map.of("a", "5", "b", "5"), "", "program", false));
            table.add(new TestRow("POST /items", TestRow.POSITIVE, Map.of("a", "1", "b", "5"), "", "program", false));
            table.add(new TestRow("POST /items", TestRow.POSITIVE, Map.of("a", "5", "b", "10"), "", "program", false));
            ParamHttpVerifier.Report report = new ParamHttpVerifier(SwaggerSpec.parse(SWAGGER), base).verify(table);   // 不指定 = BCC
            List<Map<String, String>> positives = report.table.find("POST /items", TestRow.POSITIVE).stream().map(TestRow::values).toList();
            assertTrue(positives.stream().noneMatch(r -> !r.get("a").equals("5") && !r.get("b").equals("5")), "預設 BCC 一列只換一個值：" + positives);
            assertTrue(positives.stream().anyMatch(r -> r.get("a").equals("1")) && positives.stream().anyMatch(r -> r.get("b").equals("10")), positives.toString());
        } finally {
            s.stop(0);
        }
    }

    @Test
    void comparingFailedAndPassedRowsFindsTheValue() {
        List<FailureSuspects.Row> rows = new ArrayList<>();
        // grade=4 只出現在失敗的列
        rows.add(new FailureSuspects.Row("students", Map.of("grade", "4", "dept", "CS"), true));
        rows.add(new FailureSuspects.Row("students", Map.of("grade", "4", "dept", "EE"), true));
        rows.add(new FailureSuspects.Row("students", Map.of("grade", "1", "dept", "CS"), false));
        rows.add(new FailureSuspects.Row("students", Map.of("grade", "2", "dept", "EE"), false));
        // credits=4、capacity=200 各自都在通過的列出現過，一起時才失敗
        rows.add(new FailureSuspects.Row("courses", lhm("credits", "4", "capacity", "200", "fee", "0"), true));
        rows.add(new FailureSuspects.Row("courses", lhm("credits", "4", "capacity", "200", "fee", "100"), true));
        rows.add(new FailureSuspects.Row("courses", lhm("credits", "4", "capacity", "1", "fee", "0"), false));
        rows.add(new FailureSuspects.Row("courses", lhm("credits", "1", "capacity", "200", "fee", "100"), false));
        List<String> out = FailureSuspects.analyze(rows);
        String all = String.join("\n", out);
        assertTrue(all.contains("單一值 grade=4：出現在 2 列"), all);
        assertTrue(all.contains("兩個值 credits=4＋capacity=200：一起出現在 2 列"), all);
        assertFalse(all.contains("單一值 credits=4"), all);
    }

    @Test
    void valuesSeenInOnlyOneFailedRowAreNotAllBlamed() {
        List<FailureSuspects.Row> rows = new ArrayList<>();
        // status=enrolled 讓 3 列失敗；第 1 列另外還有 score=0、id=50 只出現這一次，不是原因
        rows.add(new FailureSuspects.Row("e", lhm("status", "enrolled", "score", "0", "id", "50"), true));
        rows.add(new FailureSuspects.Row("e", lhm("status", "enrolled", "score", "80", "id", "1"), true));
        rows.add(new FailureSuspects.Row("e", lhm("status", "enrolled", "score", "70", "id", "2"), true));
        // 這一列只有 note=x 是獨有的：就是它
        rows.add(new FailureSuspects.Row("e", lhm("status", "active", "score", "80", "id", "1", "note", "x"), true));
        // 這一列有兩個獨有的值，只失敗一次，看不出是哪一個
        rows.add(new FailureSuspects.Row("e", lhm("status", "active", "score", "100", "id", "9"), true));
        rows.add(new FailureSuspects.Row("e", lhm("status", "active", "score", "80", "id", "1"), false));
        rows.add(new FailureSuspects.Row("e", lhm("status", "active", "score", "70", "id", "2"), false));
        String all = String.join(" / ", FailureSuspects.analyze(rows));
        assertTrue(all.contains("單一值 status=enrolled：出現在 3 列"), all);
        assertTrue(all.contains("單一值 note=x：出現在 1 列"), all);
        assertFalse(all.contains("單一值 score=0"), all);
        assertFalse(all.contains("單一值 id=50"), all);
        assertFalse(all.contains("單一值 score=100"), all);
        assertTrue(all.contains("另外 1 列各有好幾個值") && all.contains("score=100、id=9"), all);
    }

    @Test
    void negationOnlyFlipsWhenItIsRightBeforeThePhrase() {
        String swagger = """
                {"openapi":"3.0.0","paths":{"/c":{"post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object",
                  "properties":{"startDate":{"type":"string","format":"date"},
                                "endDate":{"type":"string","format":"date","description":"不可空白，且必須晚於 startDate"},
                                "minFee":{"type":"number"},
                                "maxFee":{"type":"number","description":"must not be less than minFee"}}}}}},
                  "responses":{"201":{"description":"ok"}}}}}}
                """;
        SwaggerSpec spec = SwaggerSpec.parse(swagger);
        List<String> found = ParamDependencies.find(spec).stream().map(ParamDependencies.Dependency::text).toList();
        assertTrue(found.contains("startDate < endDate"), "「不可空白」的「不」不能把「晚於」反過來：" + found);
        assertTrue(found.contains("minFee <= maxFee"), "must not be less than 是 ≥：" + found);
    }

    @Test
    void aWholeBodyInOneCellIsComparedFieldByField() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("suspects");
        String report = """
                {"name":"t","scenarioResults":[
                  {"name":"POST /s - POSITIVE","sectionIndex":1,"failed":true,"exampleData":{"reqBody":{"birthDate":"9999-12-31","grade":2,"contact":{"city":"A"}}}},
                  {"name":"POST /s - POSITIVE","sectionIndex":1,"failed":false,"exampleData":{"reqBody":{"birthDate":"2020-01-01","grade":2,"contact":{"city":"A"}}}},
                  {"name":"POST /s - POSITIVE","sectionIndex":1,"failed":false,"exampleData":{"reqBody":{"birthDate":"2020-01-01","grade":3,"contact":{"city":"B"}}}}]}
                """;
        java.nio.file.Files.writeString(dir.resolve("t.karate-json.txt"), report);
        String all = String.join(" / ", FailureSuspects.analyze(FailureSuspects.fromKarateReports(dir)));
        assertTrue(all.contains("單一值 reqBody.birthDate=9999-12-31"), all);
        assertFalse(all.contains("contact.city"), all);
    }

    @Test
    void combinationRowsAreMediumAndFindingsAreKnownIssues() {
        String swagger = """
                {"openapi":"3.0.0","servers":[{"url":"http://placeholder"}],"paths":{"/things":{"get":{"parameters":[
                    {"name":"page","in":"query","required":true,"schema":{"type":"integer","minimum":1,"maximum":10}},
                    {"name":"tag","in":"query","schema":{"type":"string","enum":["a","b","c"]}}],
                  "responses":{"200":{"description":"ok"},"400":{"description":"bad"}}}}}}
                """;
        SwaggerSpec spec = SwaggerSpec.parse(swagger);
        String script = "Feature: t\n\n  Background:\n    * url 'http://x'\n\n"
                + "  Scenario Outline: GET /things - POSITIVE\n    Given path '/things'\n    And param page = '<page>'\n    And param tag = '<tag>'\n"
                + "    When method get\n    Then " + StatusSets.POSITIVE_MATCH + "\n    Examples:\n      | page | tag |\n"
                + "      | 5 | a |\n      | 7 | b |\n      | 5 | c |\n\n"
                + "  # API_BUG: 回 500\n  Scenario: GET /things - boom\n    Given path '/things'\n    And param page = 3\n"
                + "    When method get\n    Then status 200\n";
        CaseLevels.Result r = CaseLevels.apply(script, spec, new ParamTable(), Map.of("GET /things", Map.of("page", "5", "tag", "a")), List.of());
        String out = r.content();
        int medium = out.indexOf("@medium");
        assertTrue(medium > 0 && out.substring(medium, out.indexOf("@minor", medium)).contains("| 7 | b |"), "兩個值都換掉的組合列是中等：" + out);
        assertTrue(out.contains("@important @regression @known-issue"), "已經找到的問題加 @known-issue：" + out);
        assertEquals(1, r.counts().get(CaseLevels.Level.KNOWN_ISSUE));
    }

    private static Map<String, String> lhm(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }
}
