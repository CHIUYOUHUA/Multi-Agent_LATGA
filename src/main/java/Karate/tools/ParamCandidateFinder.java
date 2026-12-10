package Karate.tools;

import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 依 Swagger 約束用程式找出參數的候選值（等價劃分 + 邊界值分析），不呼叫 LLM。
 *
 * 每個候選值都用 ParamConstraint.validate 驗算過：標成 VALID 的一定合法、標成 INVALID 的一定違規，
 * 驗算不符的直接丟掉。參數 Agent 從這裡取值來判斷；Agent 失敗時，程式也能只靠這些值產生參數表。
 */
public final class ParamCandidateFinder {

    private ParamCandidateFinder() {}

    public enum Kind {
        /** 符合所有約束 */
        VALID,
        /** 違反約束 */
        INVALID,
        /** 符合 Swagger 約束，但應該不存在的資源（只能猜，靠實際回應確認） */
        NOT_FOUND_GUESS,
        /** Swagger 沒寫，依參數規則表預期 API 要拒絕 */
        EXPECT_REJECT
    }

    /** @param partition 這個值代表的等價類別，例如 "BVA 最大值" */
    public record Candidate(String value, Kind kind, String partition) {}

    /** 長度超過這個值就不產生邊界字串（太長的值放進 Examples 沒有意義）。 */
    private static final int MAX_BOUNDARY_LENGTH = 1000;
    private static final String INJECTION = "' OR 1=1";
    /** 沒寫 maxLength 時，用這個長度當上端邊界，再往外試隱含上限。 */
    private static final int COMMON_MAX_LENGTH = 255;
    private static final String TEXT = "abcdefghijklmnopqrstuvwxyz";
    private static final String[] FORMAT_SAMPLES = {
            "abc", "abc123", "ABC", "12345", "1", "true", "2024-01-15", "2024-01-15T10:00:00Z",
            "user@example.com", "123e4567-e89b-12d3-a456-426614174000", "https://example.com",
            "AB", "ab", "A1", "a-b_c.d", "2024", "2024-01"
    };

    /** 沒有邊界的參數，合法值要列舉幾個 */
    public static final int ENUMERATION_VALID_TARGET = 5;
    /** 沒有邊界的參數，被拒絕的值至少要幾個（不存在的名稱、純數字） */
    public static final int ENUMERATION_REJECTED_TARGET = 2;

    /** 路徑參數只寫 string、沒有任何約束：沒有邊界可測，用等價劃分和列舉。 */
    public static boolean usesEnumeration(ParamConstraint p) {
        return "path".equals(p.in) && "string".equals(p.type) && p.enumValues.isEmpty()
                && p.minLength == null && p.maxLength == null && p.pattern == null && p.format == null;
    }

    /**
     * 依參數規則表產生測試值。有邊界的參數固定六個：正常、下邊界、上邊界、低於下邊界、超過上邊界、異常；
     * 必填欄位另外加一個「缺失」。沒有邊界的（enum、路徑的自由文字）用等價劃分和列舉。
     */
    public static List<Candidate> find(ParamConstraint p) {
        Map<String, Candidate> out = new LinkedHashMap<>();

        if (!p.examples.isEmpty()) add(out, p, p.examples.get(0), Kind.VALID, NORMAL);

        if (!p.enumValues.isEmpty()) {
            for (String v : spreadEnum(p.enumValues)) add(out, p, v, Kind.VALID, "enum 值");
            add(out, p, "notInEnumValue", Kind.INVALID, "不在 enum 內");
            String first = p.enumValues.get(0);
            String flipped = first.equals(first.toUpperCase()) ? first.toLowerCase() : first.toUpperCase();
            add(out, p, flipped, Kind.INVALID, "enum 大小寫不符");
            if ("integer".equals(p.type) || "number".equals(p.type)) addEnumRange(out, p);
            else add(out, p, otherCharacters(first), Kind.INVALID, "不在 enum 內（長度相同、字元種類不同）");
        } else if ("integer".equals(p.type) || "number".equals(p.type)) {
            addNumeric(out, p);
        } else if ("boolean".equals(p.type)) {
            add(out, p, "true", Kind.VALID, "布林 true");
            add(out, p, "false", Kind.VALID, "布林 false");
            add(out, p, "yes", Kind.INVALID, ABNORMAL);
        } else {
            addString(out, p);
        }

        addMissing(out, p);
        if (usesEnumeration(p)) add(out, p, "nonexistent-zzz-999", Kind.NOT_FOUND_GUESS, "不存在的資源");
        return new ArrayList<>(out.values());
    }

    /** 每個參數每個類別最多幾列 */
    public static final int MAX_ROWS_PER_PARAM = 14;
    /** 等價類別的名稱：Agent 提供了自己的值，程式就不用再補這一類 */
    public static final String NORMAL = "正常值";
    public static final String ABNORMAL = "異常值";
    /** Swagger 沒寫，依參數規則表預期 API 要拒絕；API 接受了要由人或 Agent 2 判斷 */
    public static final String TO_JUDGE = "待判斷";

    /** 要送進某個類別的候選值。 */
    public static List<Candidate> forClass(ParamConstraint p, String cls) {
        List<Candidate> out = new ArrayList<>();
        for (Candidate c : find(p))
            if ((c.kind() == Kind.VALID) == TestRow.POSITIVE.equals(cls)) out.add(c);
        return out;
    }

    /** 一個合法的典型值；找不到回傳 null（例如有 pattern 但程式猜不出來）。 */
    public static String typical(ParamConstraint p) {
        for (Candidate c : find(p)) if (c.kind() == Kind.VALID && !SpecialValues.isToken(c.value())) return c.value();
        return null;
    }

    /** enum 的每個值是同一個等價類，平均取幾個就夠了，不用全部測（有的 enum 有幾百個值）。 */
    private static List<String> spreadEnum(List<String> values) {
        int n = values.size();
        if (n <= ENUMERATION_VALID_TARGET) return values;
        List<String> out = new ArrayList<>();
        for (int i = 0; i < ENUMERATION_VALID_TARGET; i++) out.add(values.get(i * (n - 1) / (ENUMERATION_VALID_TARGET - 1)));
        return out;
    }

    /**
     * 數字的 enum 除了不是數字的值，還有兩個等價類別：範圍內但不在 enum 裡的數字，和範圍外的數字（邊界外一步）。
     * 範圍用 minimum／maximum，沒寫就用 enum 的最小、最大值。
     */
    private static void addEnumRange(Map<String, Candidate> out, ParamConstraint p) {
        boolean isInt = "integer".equals(p.type);
        double step = isInt ? 1 : 0.01;
        List<Double> nums = new ArrayList<>();
        for (String v : p.enumValues) {
            try { nums.add(Double.parseDouble(v)); } catch (NumberFormatException ignored) { return; }
        }
        double enumMin = nums.stream().min(Double::compare).orElseThrow(), enumMax = nums.stream().max(Double::compare).orElseThrow();
        double lo = p.minimum != null ? p.minimum : enumMin, hi = p.maximum != null ? p.maximum : enumMax;
        for (double v : new double[]{enumMin + step, enumMin - step, enumMax - step, enumMax + step}) {
            if (v < lo || v > hi || nums.contains(v)) continue;
            add(out, p, num(v, isInt), Kind.INVALID, "不在 enum 內（範圍內）");
            break;
        }
        add(out, p, num(p.minimum != null && p.exclusiveMinimum ? lo : lo - step, isInt), Kind.INVALID, "BVA 低於下邊界");
        add(out, p, num(p.maximum != null && p.exclusiveMaximum ? hi : hi + step, isInt), Kind.INVALID, "BVA 超過上邊界");
    }

    /** 和 enum 值長度相同、字元種類不同：有字母就換成數字，全是數字就換成字母。 */
    private static String otherCharacters(String sample) {
        if (sample.isEmpty()) return null;
        boolean digitsOnly = sample.chars().allMatch(Character::isDigit);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sample.length(); i++) sb.append(digitsOnly ? TEXT.charAt(i % TEXT.length()) : (char) ('1' + i % 9));
        return sb.toString();
    }

    private static void addNumeric(Map<String, Candidate> out, ParamConstraint p) {
        boolean isInt = "integer".equals(p.type);
        boolean int64 = "int64".equals(p.format);
        double step = isInt ? 1 : 0.01;
        Double min = p.minimum, max = p.maximum;
        String top = int64 ? "9223372036854775807" : "2147483647";
        String overTop = int64 ? "9223372036854775808" : "2147483648";
        // 只有上限：下端用型別下限。完全沒範圍：規則表用 ±型別上限
        String bottom = int64 ? "-9223372036854775808" : max != null ? "-2147483648" : "-2147483647";
        String overBottom = int64 ? "-9223372036854775809" : "-2147483649";

        if (min != null && max != null) add(out, p, num((min + max) / 2, isInt), Kind.VALID, NORMAL);
        else if (min != null) add(out, p, min <= 50 ? "50" : num(min + 10, isInt), Kind.VALID, NORMAL);
        else if (max != null) add(out, p, max >= 50 ? "50" : num(max - 10, isInt), Kind.VALID, NORMAL);
        else add(out, p, isInt ? "50" : "0.5", Kind.VALID, NORMAL);

        if (isInt && isId(p) && max == null) {
            // id 的下端是最小的 id，低於它的 0 是異常的邊界外值；存不存在要看真實 API
            add(out, p, num(min == null ? 1 : p.exclusiveMinimum ? min + 1 : min, true), Kind.VALID, "BVA 下邊界");
            add(out, p, top, Kind.VALID, "BVA 上邊界");
            addRejected(out, p, min == null ? "0" : num(p.exclusiveMinimum ? min : min - 1, true), "BVA 低於下邊界");
            addRejected(out, p, overTop, "BVA 超過上邊界");
            add(out, p, "abc", Kind.INVALID, ABNORMAL);
            return;
        }

        add(out, p, min == null ? bottom : num(p.exclusiveMinimum ? min + step : min, isInt), Kind.VALID, "BVA 下邊界");
        add(out, p, max == null ? top : num(p.exclusiveMaximum ? max - step : max, isInt), Kind.VALID, "BVA 上邊界");
        addRejected(out, p, min == null ? overBottom : num(p.exclusiveMinimum ? min : min - step, isInt), "BVA 低於下邊界");
        addRejected(out, p, max == null ? overTop : num(p.exclusiveMaximum ? max : max + step, isInt), "BVA 超過上邊界");
        add(out, p, "abc", Kind.INVALID, ABNORMAL);
    }

    /** 違反 Swagger 的是 INVALID；Swagger 沒寫，就是依規則表預期拒絕。兩種都預期 API 拒絕，差別在 API 接受時的意義不同。 */
    private static void addRejected(Map<String, Candidate> out, ParamConstraint p, String value, String partition) {
        add(out, p, value, Kind.INVALID, partition);
        add(out, p, value, "path".equals(p.in) ? Kind.NOT_FOUND_GUESS : Kind.EXPECT_REJECT, partition);
    }

    public static boolean isId(ParamConstraint p) {
        String name = p.name.substring(p.name.lastIndexOf('.') + 1);
        return name.matches("(?i)id") || name.matches(".*(_id|Id|ID)");
    }

    private static void addString(Map<String, Candidate> out, ParamConstraint p) {
        if (p.pattern != null) addPattern(out, p);
        else if ("date".equals(p.format)) addDate(out, p, "");
        else if ("date-time".equals(p.format)) addDate(out, p, "T00:00:00Z");
        else if ("email".equals(p.format) || (p.format == null && lastName(p).matches("(?i).*e?mail.*"))) addEmail(out, p);
        else if (p.format != null) addFormat(out, p);
        else if (lastName(p).matches("(?i).*(phone|mobile|tel).*")) addLengths(out, p, "0912345678", "09abc45678");
        else if (lastName(p).matches("(?i)(.*_)?name|.*Name") && !"header".equals(p.in)) addLengths(out, p, "王小明", INJECTION);
        else addLengths(out, p, null, null);
    }

    private static String lastName(ParamConstraint p) {
        return p.name.substring(p.name.lastIndexOf('.') + 1);
    }

    /** @param normal 語意欄位的真實樣本；null 用一般文字。abnormal 同理 */
    private static void addLengths(Map<String, Candidate> out, ParamConstraint p, String normal, String abnormal) {
        Integer min = p.minLength, max = p.maxLength;

        // 路徑參數是資源的識別值，沒有邊界，用等價劃分和列舉：存在的值由 ParamHttpVerifier 從真實 API 列舉
        if (usesEnumeration(p)) {
            add(out, p, text(10), Kind.VALID, NORMAL);
            add(out, p, "12345", Kind.NOT_FOUND_GUESS, "不存在的資源（純數字）");
            return;
        }
        int typical = min == null && max == null ? 10 : max == null ? min + 5 : min == null ? Math.min(5, max) : (min + max) / 2;
        // 正常值只取一個：語意樣本放不進約束時才用一般文字
        if (normal != null) add(out, p, normal, Kind.VALID, NORMAL);
        if (out.values().stream().noneMatch(c -> NORMAL.equals(c.partition()))) add(out, p, text(Math.max(1, typical)), Kind.VALID, NORMAL);

        add(out, p, "a".repeat(Math.max(1, min == null ? 1 : min)), Kind.VALID, "BVA 下邊界");
        if (max != null && max >= MAX_BOUNDARY_LENGTH) max = null;
        add(out, p, "a".repeat(max == null ? COMMON_MAX_LENGTH : max), Kind.VALID, "BVA 上邊界");
        // minLength 預設是 0，只寫上限時長度沒有下邊界外的值；完全沒限制時規則表把空字串當下邊界外
        if (min != null) addRejected(out, p, min > 1 ? "a".repeat(min - 1) : "", "BVA 低於下邊界");
        else if (max == null && !"header".equals(p.in)) addRejected(out, p, "", "BVA 低於下邊界");
        addRejected(out, p, "a".repeat((max == null ? COMMON_MAX_LENGTH : max) + 1), "BVA 超過上邊界");

        if (abnormal != null) addRejected(out, p, abnormal, ABNORMAL);
        else addAbnormal(out, p);
    }

    /** 查詢參數的 null 就是不帶，用注入字串；header 放不進特殊值。 */
    private static void addAbnormal(Map<String, Candidate> out, ParamConstraint p) {
        if ("query".equals(p.in)) addRejected(out, p, INJECTION, ABNORMAL);
        else if ("body".equals(p.in)) addRejected(out, p, p.array || p.nullable ? SpecialValues.BLANK : SpecialValues.NULL, ABNORMAL);
    }

    private static void addPattern(Map<String, Candidate> out, ParamConstraint p) {
        PatternSamples s = PatternSamples.of(p.pattern);
        // 符合 pattern 的值很多，能放得進去就用符合語意的真實樣本，其次才是程式試出來的
        String semantic = semanticSample(p);
        if (semantic != null && p.validate(semantic) == null) add(out, p, semantic, Kind.VALID, NORMAL);
        if (s == null) {
            for (String sample : FORMAT_SAMPLES) {
                add(out, p, sample, Kind.VALID, NORMAL);
                if (!out.isEmpty()) break;
            }
        } else {
            if (out.isEmpty()) add(out, p, s.typical, Kind.VALID, NORMAL);
            add(out, p, s.lowest, Kind.VALID, "BVA 下邊界");
            add(out, p, s.highest, Kind.VALID, "BVA 上邊界");
            add(out, p, s.typical.substring(0, s.typical.length() - 1), Kind.INVALID, "BVA 低於下邊界");
            add(out, p, s.typical + s.typical.charAt(s.typical.length() - 1), Kind.INVALID, "BVA 超過上邊界");
            add(out, p, s.withoutPrefix, Kind.INVALID, ABNORMAL);
        }
        if (s == null) add(out, p, "!!invalid!!", Kind.INVALID, ABNORMAL);
    }

    private static String semanticSample(ParamConstraint p) {
        if (lastName(p).matches("(?i).*(phone|mobile|tel).*")) return "0912345678";
        if (lastName(p).matches("(?i).*e?mail.*")) return "user@example.com";
        return null;
    }

    /** @param suffix date-time 要接在日期後面的時間 */
    /**
     * 日期的正常值用固定的過去日期：用今天的話每天產生的腳本都不一樣（實驗無法重現），
     * 生日這類「不能是未來」的欄位也可能被拒絕。
     */
    static final String NORMAL_DATE = "2020-06-15";

    private static void addDate(Map<String, Candidate> out, ParamConstraint p, String suffix) {
        add(out, p, NORMAL_DATE + suffix, Kind.VALID, NORMAL);
        add(out, p, "1970-01-01" + suffix, Kind.VALID, "BVA 下邊界");
        add(out, p, "9999-12-31" + suffix, Kind.VALID, "BVA 上邊界");
        addRejected(out, p, "0000-01-01" + suffix, "BVA 低於下邊界");
        addRejected(out, p, "10000-01-01" + suffix, "BVA 超過上邊界");
        add(out, p, "2024-13-01" + suffix, Kind.INVALID, ABNORMAL);
    }

    private static void addEmail(Map<String, Candidate> out, ParamConstraint p) {
        add(out, p, "a@b.com", Kind.VALID, NORMAL);
        add(out, p, "a@b.co", Kind.VALID, "BVA 下邊界");
        add(out, p, "a".repeat(248) + "@b.com", Kind.VALID, "BVA 上邊界");
        addRejected(out, p, "userexample.com", "BVA 低於下邊界");
        addRejected(out, p, "a".repeat(249) + "@b.com", "BVA 超過上邊界");
        addRejected(out, p, INJECTION, ABNORMAL);
    }

    private static void addFormat(Map<String, Candidate> out, ParamConstraint p) {
        for (String sample : FORMAT_SAMPLES) {
            add(out, p, sample, Kind.VALID, NORMAL);
            if (!out.isEmpty()) break;
        }
        add(out, p, "notAValidFormat", Kind.INVALID, ABNORMAL);
    }

    /** 必填欄位逐一缺失；選填的「不帶」由物件規則的最小物件涵蓋。路徑參數和 header 放不進這個值。 */
    private static void addMissing(Map<String, Candidate> out, ParamConstraint p) {
        if (!"query".equals(p.in) && !"body".equals(p.in)) return;
        if (p.required) add(out, p, SpecialValues.MISSING, Kind.INVALID, "必填缺失");
        else if (p.requiredInParent) out.put(SpecialValues.MISSING, new Candidate(SpecialValues.MISSING, Kind.INVALID, "內層必填缺失"));
    }

    private static String text(int length) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < length; i++) sb.append(TEXT.charAt(i % TEXT.length()));
        return sb.toString();
    }

    private static String num(double v, boolean isInt) {
        if (isInt) return String.valueOf((long) Math.floor(v));
        // 四捨五入去掉 0.1 + 0.01 這類的浮點誤差
        return BigDecimal.valueOf(v).setScale(6, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    /** 驗算後才收：宣稱合法卻違規、或宣稱違規卻合法的值都不要。 */
    private static void add(Map<String, Candidate> out, ParamConstraint p, String value, Kind kind, String partition) {
        if (value == null || (value.isBlank() && !value.isEmpty()) || out.containsKey(value)) return;
        boolean valid = p.validate(value) == null;
        boolean expectValid = kind != Kind.INVALID;
        if (valid == expectValid) out.put(value, new Candidate(value, kind, partition));
    }
}
