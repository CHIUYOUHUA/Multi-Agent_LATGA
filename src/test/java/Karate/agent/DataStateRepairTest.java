package Karate.agent;

import Karate.tools.SwaggerSpec;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 合併後實跑的資料狀態（預期成功卻回 404 / 409）：開合併後 Agent 時交給修復，
 * 只准把參照用的 id 換成 API 真實存在的資料，規則表算出來的邊界值不能換。
 */
class DataStateRepairTest {

    private static final String SWAGGER = """
            {"openapi":"3.0.0","servers":[{"url":"http://placeholder"}],"paths":{
              "/cart":{"post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object","required":["productId","quantity"],
                "properties":{"productId":{"type":"integer","minimum":1},"quantity":{"type":"integer","minimum":1,"maximum":99}}}}}},
                "responses":{"201":{"description":"ok"},"400":{"description":"bad"},"409":{"description":"stock"}}}}}}
            """;

    private static final String SCRIPT = "Feature: t\n\n  Background:\n    * url 'http://x'\n\n  #001\n  Scenario Outline: add\n    Given path '/cart'\n"
            + "    And request { \"productId\": <productId>, \"quantity\": <quantity> }\n    When method post\n"
            + "    Then match [200, 201, 202, 204] contains responseStatus\n    Examples:\n      | productId | quantity |\n      | 1 | 99 |\n";

    private static Failure failure(int status, String expected, String request) {
        return new Failure("add|" + status, "add", "POST /cart", "status mismatch", null, request, status, "{\"error\":\"庫存不足\"}",
                expected, 1, null, Set.of(0));
    }

    private static final String POSITIVE = "斷言允許的狀態碼：[200, 201, 202, 204]";

    @Test
    void positiveRowsThatGet404Or409AreDataState() {
        assertTrue(ErrorJudgeAgent.isDataStateFailure(failure(409, POSITIVE, "POST http://x/cart")));
        assertTrue(ErrorJudgeAgent.isDataStateFailure(failure(404, POSITIVE, "GET http://x/cart/2")));
        assertFalse(ErrorJudgeAgent.isDataStateFailure(failure(400, POSITIVE, "POST http://x/cart")), "400 是值的問題，不是資料狀態");
        assertFalse(ErrorJudgeAgent.isDataStateFailure(failure(409, "斷言允許的狀態碼：[400, 409]", "POST http://x/cart")),
                "預期失敗的列回 409 是測試通過的方向，不是資料狀態");
    }

    @Test
    void mergedJudgeSendsDataStateToRepairWithoutAskingTheModel() {
        // 沒有模型：規則判得出來就不需要模型；PUT 也算（以前只有 POST 409、DELETE 404）
        ErrorJudgeAgent judge = new ErrorJudgeAgent(null, SwaggerSpec.parse(SWAGGER));
        for (Failure f : List.of(failure(409, POSITIVE, "PUT http://x/cart/1"), failure(404, POSITIVE, "GET http://x/cart/2"))) {
            Verdict v = judge.traceMerged(List.of(f), List.of()).get(0);
            assertEquals("PARAM", v.category());
            assertEquals(Verdict.Route.SCRIPT_REPAIR, v.route(), "資料狀態要先試著換成真實資料");
            assertEquals("rule", v.decidedBy());
            assertEquals("replaceExampleValue", v.tool());
            assertTrue(v.instruction().contains("fetchRealValues"), v.instruction());
        }
    }

    @Test
    void onlyReferenceIdsMayBeReplacedForDataState() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER);
        ScriptRepairTools script = new ScriptRepairTools(SCRIPT, "add", spec);
        MergedRepairTools tools = new MergedRepairTools(script, "add", spec, "POST /cart", Set.of(0), true);
        String quantity = tools.replaceExampleValue(0, "quantity", "10");
        assertTrue(quantity.contains("不能換"), "數量 99 是規則表的上邊界，資料狀態也不能換：" + quantity);
        String product = tools.replaceExampleValue(0, "productId", "3");
        assertTrue(product.contains("已修改"), product);
        assertTrue(script.script().contains("| 3 | 99 |"), "只換 id，數量保持 99：" + script.script());

        MergedRepairTools notDataState = new MergedRepairTools(new ScriptRepairTools(SCRIPT, "add", spec), "add", spec, "POST /cart", Set.of(0), false);
        assertTrue(notDataState.replaceExampleValue(0, "productId", "3").contains("不能換"), "不是資料狀態時，規則表的值照舊不能換");
    }

    @Test
    void realValuesKeepEachRecordSoIdsAndStockStayPaired() throws Exception {
        String body = "{\"total\":2,\"items\":[{\"id\":1,\"stock\":30,\"tags\":[\"a\"]},{\"id\":3,\"stock\":200,\"tags\":[]}]}";
        var n = new com.fasterxml.jackson.databind.ObjectMapper().readTree(ParamTools.realValuesJson(body));
        assertEquals(2, n.path("records").size());
        assertEquals(3, n.path("records").get(1).path("id").asInt());
        assertEquals(200, n.path("records").get(1).path("stock").asInt(), "同一筆的 id 和庫存要放在一起，Agent 才選得出庫存夠的商品");
        assertFalse(n.path("records").get(0).has("tags"), "只留純量欄位");
        assertTrue(n.path("values").toString().contains("200"), "原本的值清單還在");
        var top = new com.fasterxml.jackson.databind.ObjectMapper().readTree(ParamTools.realValuesJson("[{\"id\":7}]"));
        assertEquals(7, top.path("records").get(0).path("id").asInt(), "回應本身是陣列也可以");
    }

    private static final String ORDER_SWAGGER = """
            {"openapi":"3.0.0","servers":[{"url":"http://placeholder"}],"paths":{
              "/orders":{"post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object","required":["items"],
                "properties":{"items":{"type":"array","items":{"type":"object","required":["productId","quantity"],
                  "properties":{"productId":{"type":"integer","minimum":1},"quantity":{"type":"integer","minimum":1,"maximum":99}}}}}}}}},
                "responses":{"201":{"description":"ok"},"409":{"description":"stock"}}}}}}
            """;

    @Test
    void valuesInsideAJsonBodyColumnFollowTheSameRule() {
        // 整段 body 放在一格（reqBody!）時，裡面的數量一樣不能換，只能換 id
        String script = "Feature: t\n\n  Background:\n    * url 'http://x'\n\n  #001\n  Scenario Outline: order\n    Given path '/orders'\n"
                + "    And request reqBody\n    When method post\n    Then match [200, 201, 202, 204] contains responseStatus\n    Examples:\n"
                + "      | reqBody! |\n      | {\"items\":[{\"productId\":1,\"quantity\":99}]} |\n";
        SwaggerSpec spec = SwaggerSpec.parse(ORDER_SWAGGER);
        ScriptRepairTools holder = new ScriptRepairTools(script, "order", spec);
        MergedRepairTools tools = new MergedRepairTools(holder, "order", spec, "POST /orders", Set.of(0), true);
        String quantity = tools.replaceExampleValue(0, "reqBody!", "{\"items\":[{\"productId\":3,\"quantity\":10}]}");
        assertTrue(quantity.contains("items[].quantity=99") && quantity.contains("不能換"), "body 裡的上邊界 99 也不能換：" + quantity);
        String product = tools.replaceExampleValue(0, "reqBody!", "{\"items\":[{\"productId\":3,\"quantity\":99}]}");
        assertTrue(product.contains("已修改"), product);
        assertTrue(holder.script().contains("\"productId\":3,\"quantity\":99"), holder.script());
    }

    @Test
    void referenceParamsAreIdsAndPathParams() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER);
        var ep = spec.endpoint("POST /cart");
        assertTrue(MergedRepairTools.isReference(ep.param("productId")));
        assertFalse(MergedRepairTools.isReference(ep.param("quantity")));
        assertFalse(MergedRepairTools.isReference(null));
    }
}
