package Karate.tools;

/**
 * 三個等價類別的狀態碼全集。全專案只有這一份定義：
 * prompt、Fixer、合併器、清理器都從這裡取，不再各寫一份。
 */
public final class StatusSets {

    private StatusSets() {}

    public static final String POSITIVE_LIST = "[200, 201, 202, 204]";
    public static final String NEG_4XX_LIST  = "[400, 401, 403, 404, 405, 406, 409, 410, 413, 414, 415, 422, 429, 431]";
    public static final String NEG_5XX_LIST  = "[500, 502, 503]";

    public static final String POSITIVE_MATCH = "match " + POSITIVE_LIST + " contains responseStatus";
    public static final String NEG_4XX_MATCH  = "match " + NEG_4XX_LIST + " contains responseStatus";
    public static final String NEG_5XX_MATCH  = "match " + NEG_5XX_LIST + " contains responseStatus";
    /** 待判斷的值：接受或拒絕都可以，不是某一類狀態碼，所以不用全集 */
    public static final String NOT_5XX_ASSERT = "assert responseStatus < 500";

    /** 實際狀態碼對應的斷言；1xx / 3xx 回傳 null（無法歸類）。 */
    public static String matchForStatus(int code) {
        if (code >= 200 && code < 300) return POSITIVE_MATCH;
        if (code >= 400 && code < 500) return NEG_4XX_MATCH;
        if (code >= 500 && code < 600) return NEG_5XX_MATCH;
        return null;
    }

    /** TestRow 的類別對應的斷言。 */
    public static String matchForClass(String cls) {
        if (TestRow.POSITIVE.equals(cls) || TestRow.NEG_ACCEPTED.equals(cls)) return POSITIVE_MATCH;
        if (TestRow.NEG_4XX.equals(cls))  return NEG_4XX_MATCH;
        if (TestRow.NEG_5XX.equals(cls))  return NEG_5XX_MATCH;
        if (TestRow.JUDGE.equals(cls))    return NOT_5XX_ASSERT;
        return null;
    }
}
