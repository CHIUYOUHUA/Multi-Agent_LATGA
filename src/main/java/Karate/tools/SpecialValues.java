package Karate.tools;

import java.util.Set;

/**
 * 參數列裡代表「不是普通字串」的值。TestRow 的值都是字串，這些記號讓一列也能表達 null、不帶欄位、純空白，
 * 或整個 body 的形狀；送 HTTP 和寫進腳本時由 RequestBody 轉成真正的內容。
 */
public final class SpecialValues {

    private SpecialValues() {}

    /** JSON null */
    public static final String NULL = "__NULL__";
    /** 純空白字串 */
    public static final String BLANK = "__BLANK__";
    /** 這個欄位不送 */
    public static final String MISSING = "__MISSING__";

    /** 欄位名稱：這一列的 body 直接用這段文字；值是 MISSING 代表完全不送 body */
    public static final String BODY = "__body__";
    /** 欄位名稱：這一列要用的 Content-Type */
    public static final String CONTENT_TYPE = "__contentType__";
    /** 欄位名稱：正向 DELETE 要先用這段 body 建立資源，再刪掉剛建立的那一筆，腳本才能重複執行 */
    public static final String FIXTURE = "__fixture__";
    /** 統計用的值：路徑參數用的是腳本當下建立的資源 */
    public static final String CREATED = "__created__";

    public static final String BLANK_TEXT = "   ";

    private static final Set<String> TOKENS = Set.of(NULL, BLANK, MISSING);

    public static boolean isToken(String value) {
        return value != null && TOKENS.contains(value);
    }

    public static boolean isShapeKey(String key) {
        return BODY.equals(key) || CONTENT_TYPE.equals(key) || FIXTURE.equals(key);
    }
}
