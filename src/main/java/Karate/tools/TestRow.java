package Karate.tools;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 參數表中的一列：某個端點、某個測試類別下的一組參數值。
 *
 * B 線（參數線）的輸出就是一堆 TestRow；A 線（骨架線）的腳本只有 &lt;param&gt; 佔位符，
 * 合併時再把 TestRow 填進對應 Scenario Outline 的 Examples。
 *
 * @param endpointKey "GET /pets/{id}"（方法大寫 + 空白 + Swagger 路徑模板）
 * @param cls         POSITIVE / NEG_4XX / NEG_5XX
 * @param values      參數名稱 → 值（所有參數都要有值；沒被測的參數放合法典型值）
 * @param violated    違反了什麼約束（正向留空），給之後的判斷 Agent 用
 * @param source      值的來源：swagger / user / llm
 * @param confirmed   值是否來自使用者回答（問答確認過）
 */
public record TestRow(String endpointKey,
                      String cls,
                      Map<String, String> values,
                      String violated,
                      String source,
                      boolean confirmed) {

    public static final String POSITIVE = "POSITIVE";
    public static final String NEG_4XX  = "NEG_4XX";
    public static final String NEG_5XX  = "NEG_5XX";
    /** 違反規則的輸入，但 API 實際回 2xx（可能是 API 的 bug）。值還是違規的，只是斷言照實際回應。 */
    public static final String NEG_ACCEPTED = "NEG_ACCEPTED";
    /** Swagger 沒有禁止、只是規則表假設會被拒絕的值：接受或拒絕都算通過，只要求不能回 5xx，結果列入待判斷。 */
    public static final String JUDGE = "JUDGE";

    public TestRow {
        values   = values == null ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(values));
        violated = violated == null ? "" : violated;
        source   = source == null ? "" : source;
    }

    /** 把 LLM 或使用者寫的類別字串整理成三種標準值；無法辨識回傳 null。 */
    public static String normalizeClass(String raw) {
        if (raw == null) return null;
        String s = raw.trim().toUpperCase().replace('-', '_').replace(' ', '_');
        if (s.equals("POSITIVE") || s.equals("POS") || s.equals("VALID") || s.equals("2XX")) return POSITIVE;
        if (s.equals("NEG_4XX") || s.equals("NEGATIVE_4XX") || s.equals("4XX")) return NEG_4XX;
        if (s.equals("NEG_5XX") || s.equals("NEGATIVE_5XX") || s.equals("5XX")) return NEG_5XX;
        return null;
    }
}
