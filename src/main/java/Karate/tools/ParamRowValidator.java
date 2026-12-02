package Karate.tools;

import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 參數列進入參數表前的最後一關。不論值是誰寫的（Swagger、程式、真實 API、LLM）都走這裡，
 * 所以 LLM 寫錯的值進不了參數表；判斷完全是程式，不呼叫 LLM。
 *
 * 規則：
 *   POSITIVE ：所有參數都要符合 Swagger 約束
 *   NEG_4XX  ：剛好一個參數違反約束；或全部符合、但有一個路徑參數明確聲明是「不存在的資源」
 *   NEG_5XX  ：只有使用者規則提到 5xx 才接受
 * 沒給的參數會自動補合法的典型值。cookie 和 Authorization 這類認證 header 不是測試欄位，不檢查。
 */
public final class ParamRowValidator {

    private ParamRowValidator() {}

    /** @param row 通過時是整理好的 TestRow；沒通過時是 null，reason 說明原因 */
    public record Verdict(TestRow row, String reason) {
        public boolean accepted() { return row != null; }
    }

    /** 要出現在參數列裡的參數。 */
    public static List<ParamConstraint> rowParams(SwaggerSpec.Endpoint ep) {
        List<ParamConstraint> out = new ArrayList<>();
        for (ParamConstraint p : ep.params)
            if ("path".equals(p.in) || "query".equals(p.in) || "body".equals(p.in)
                    || ("header".equals(p.in) && !p.name.matches("(?i)authorization|accept|content-type"))) out.add(p);
        return out;
    }

    /** @param hasUserRules 使用者有確認過規則：source=user 的列以使用者為準，不用符合 Swagger 約束 */
    public static Verdict check(SwaggerSpec.Endpoint ep, String rawClass, Map<String, String> rawValues,
                                String violated, String source, boolean allow5xx, boolean hasUserRules) {
        String cls = TestRow.normalizeClass(rawClass);
        if (cls == null) return reject("class 只能是 POSITIVE / NEG_4XX / NEG_5XX，收到 " + rawClass);
        if (TestRow.NEG_5XX.equals(cls) && !allow5xx)
            return reject("使用者規則沒有提到 5xx，不能產生 NEG_5XX；輸入不合法一律是 4xx");

        List<ParamConstraint> params = rowParams(ep);
        Map<String, String> values = new LinkedHashMap<>();
        Map<String, String> shape = new LinkedHashMap<>();
        if (rawValues != null) {
            for (Map.Entry<String, String> e : rawValues.entrySet()) {
                if (SpecialValues.isShapeKey(e.getKey())) {
                    if (!"program".equals(source)) return reject("參數 " + e.getKey() + " 只有程式可以用");
                    shape.put(e.getKey(), e.getValue());
                    continue;
                }
                ParamConstraint p = ep.param(e.getKey());
                if (p == null) return reject("參數 " + e.getKey() + " 不在這個端點裡，可用的有 " + names(params));
                if (!params.contains(p)) continue;
                String cleaned = clean(e.getValue());
                String unsafe = unsafeReason(p, cleaned);
                if (unsafe != null) return reject(p.name + "：" + unsafe);
                values.put(p.name, cleaned);
            }
        }
        if (values.isEmpty() && shape.isEmpty() && !params.isEmpty()) return reject("values 是空的");
        boolean wholeBody = shape.containsKey(SpecialValues.BODY);

        for (ParamConstraint p : params) {
            if (values.containsKey(p.name)) continue;
            if (wholeBody && "body".equals(p.in)) continue;     // body 已經整段給了
            String typical = ParamCandidateFinder.typical(p);
            if (typical == null) return reject("缺少參數 " + p.name + "，程式也找不到它的合法值，請明確給值");
            values.put(p.name, typical);
        }

        List<String> violations = new ArrayList<>();
        for (ParamConstraint p : params) {
            if (!values.containsKey(p.name)) continue;
            String v = p.validate(values.get(p.name));
            if (v == null && missingFromItsObject(p, params, values)) v = "所屬物件的必填屬性缺失";
            if (v != null) violations.add(p.name + ": " + v);
        }

        // 整個 body 的形狀由程式產生（ObjectRules），分類已經依 Swagger 判斷過
        if (!shape.isEmpty()) {
            values.putAll(shape);
            return new Verdict(new TestRow(ep.key, cls, values, TestRow.POSITIVE.equals(cls) ? "" : violated, source, false), null);
        }

        String why = violated == null ? "" : violated.trim();
        boolean toJudge = false;
        boolean userOverride = hasUserRules && source != null && "user".equalsIgnoreCase(source.trim());
        if (userOverride) {
            if (TestRow.POSITIVE.equals(cls)) why = "";
        } else if (TestRow.POSITIVE.equals(cls)) {
            if (!violations.isEmpty()) return reject("POSITIVE 不能違反約束：" + violations);
            why = "";
        } else if (TestRow.NEG_4XX.equals(cls)) {
            if (violations.size() > 1) return reject("NEG_4XX 一列只能違反一個參數，目前違反 " + violations);
            if (violations.isEmpty()) {
                // Swagger 沒寫的限制：規則表預期拒絕的值，只有程式能標記
                boolean byRuleTable = why.contains(ParamCandidateFinder.TO_JUDGE) && ("program".equals(source) || "agent".equals(source));
                if (!byRuleTable && !declaresNotFound(params, why))
                    return reject("這些值全部符合約束，不是 NEG_4XX。如果是不存在的資源，"
                            + "violated 要寫「路徑參數名: 資源不存在」");
                toJudge = byRuleTable;  // 沒有違反 Swagger，不能要求一定被拒絕；違反 Swagger 的值不會走到這裡
            } else {
                why = violations.get(0);       // 用程式算出來的原因，比 LLM 寫的可靠
            }
        }

        String src = source == null || source.isBlank() ? "llm" : source.trim().toLowerCase();
        return new Verdict(new TestRow(ep.key, toJudge ? TestRow.JUDGE : cls, values, why, src, "user".equals(src)), null);
    }

    /** 選填物件裡的必填屬性：物件有帶（有其他屬性）卻缺這個屬性才算違規；整個物件都沒帶是合法的。 */
    private static boolean missingFromItsObject(ParamConstraint p, List<ParamConstraint> params, Map<String, String> values) {
        if (!p.requiredInParent || !SpecialValues.MISSING.equals(values.get(p.name))) return false;
        int dot = p.name.lastIndexOf('.');
        if (dot < 0) return false;
        String prefix = p.name.substring(0, dot + 1);
        for (ParamConstraint other : params)
            if (other != p && other.name.startsWith(prefix) && !SpecialValues.MISSING.equals(values.get(other.name))) return true;
        return false;
    }

    private static boolean declaresNotFound(List<ParamConstraint> params, String violated) {
        if (!(violated.contains("不存在") || violated.toLowerCase().contains("not found")
                || violated.toLowerCase().contains("nonexistent"))) return false;
        for (ParamConstraint p : params)
            if ("path".equals(p.in) && violated.contains(p.name)) return true;
        return false;
    }

    /** 放進 URL 或 header 會壞掉的值。查詢參數和 body 用可以表達型別的欄位，什麼值都放得進去。 */
    private static String unsafeReason(ParamConstraint p, String value) {
        if (value.contains("\n")) return "值不能含換行";
        if ("query".equals(p.in) || "body".equals(p.in)) return null;
        if (value.isEmpty()) return "路徑參數和 header 不能是空字串（Examples 的空格子會讓路徑壞掉）";
        if (SpecialValues.isToken(value)) return "路徑參數和 header 不能是 null、純空白或缺失";
        if (value.contains("|")) return "值不能含 |";
        if (value.contains("'") || value.contains("\"") || value.contains("<") || value.contains(">"))
            return "值不能含引號或角括號（代入步驟後會變成語法錯誤）";
        if ("path".equals(p.in) && value.matches(".*[/?#%\\s\\\\].*"))
            return "路徑參數不能含 / ? # % 空白或反斜線";
        return null;
    }

    private static String clean(String v) {
        String s = v == null ? "" : v.trim();
        while (s.length() >= 2 && ((s.startsWith("'") && s.endsWith("'")) || (s.startsWith("\"") && s.endsWith("\""))))
            s = s.substring(1, s.length() - 1).trim();
        return s;
    }

    private static List<String> names(List<ParamConstraint> params) {
        List<String> out = new ArrayList<>();
        params.forEach(p -> out.add(p.name));
        return out;
    }

    private static Verdict reject(String reason) {
        return new Verdict(null, reason);
    }
}
