package Karate.tools;

import java.util.*;
import java.util.function.Function;

/**
 * MutationOperators v1.0
 *
 * ════════════════════════════════════════════════════════════════════════════
 * 功能：對 LLM 生成的單一語意種子值，做系統化的結構變形，保證多樣性。
 *
 * 設計原則：
 *   - 多樣性不該讓 LLM 自己決定（LLM 天生會在同溫層打轉），而是用固定、
 *     可重複使用的運算子清單，結構上保證每次變形出來的候選不一樣
 *   - 每個運算子都是純函式：輸入種子值，輸出變異後的候選值
 *   - 要新增運算子，直接在 OPERATORS 這個 Map 裡加一筆即可，
 *     ParameterValueQLearner 會自動把它納入可選擇的 action 空間
 * ════════════════════════════════════════════════════════════════════════════
 */
public class MutationOperators {

    public static final Map<String, Function<String, String>> OPERATORS = new LinkedHashMap<>();

    static {
        OPERATORS.put("boundary_shift", MutationOperators::boundaryShift);
        OPERATORS.put("type_confusion", MutationOperators::typeConfusion);
        OPERATORS.put("format_break", MutationOperators::formatBreak);
        OPERATORS.put("length_extreme", MutationOperators::lengthExtreme);
        OPERATORS.put("encoding_anomaly", MutationOperators::encodingAnomaly);
        OPERATORS.put("null_or_empty", MutationOperators::nullOrEmpty);
    }

    private static final Random RANDOM = new Random();

    /** 長度邊界位移：截成極短，或重複到很長 */
    public static String boundaryShift(String seed) {
        if (seed == null || seed.isEmpty()) return "x";
        return RANDOM.nextBoolean() ? seed.substring(0, 1) : seed.repeat(5);
    }

    /** 型別錯置：塞數字、負數、0 這種跟原本語意型別不符的值 */
    public static String typeConfusion(String seed) {
        String[] candidates = {"12345", "-1", "0", "true", "NaN"};
        return candidates[RANDOM.nextInt(candidates.length)];
    }

    /** 格式破壞：拿掉關鍵分隔符號（@、.、-、/ 等），破壞格式規則 */
    public static String formatBreak(String seed) {
        if (seed == null) return "###";
        String broken = seed.replaceAll("[@.\\-/]", "");
        return broken.isEmpty() ? seed + "###" : broken;
    }

    /** 長度極端：空字串，或超長字串 */
    public static String lengthExtreme(String seed) {
        if (RANDOM.nextBoolean()) return "";
        String base = (seed == null || seed.isEmpty()) ? "x" : seed;
        return base.repeat(50);
    }

    /** 編碼異常：多餘空白、大小寫互換、特殊字元 */
    public static String encodingAnomaly(String seed) {
        if (seed == null) seed = "";
        String[] variants = {
                seed + "  ", "  " + seed, seed.toUpperCase(),
                seed + "%00", seed + "<script>"
        };
        return variants[RANDOM.nextInt(variants.length)];
    }

    /** null / 空值：測試必填驗證是否確實生效 */
    public static String nullOrEmpty(String seed) {
        return RANDOM.nextBoolean() ? "" : null;
    }

    /** 依運算子名稱套用變異，找不到則原樣返回種子值 */
    public static String apply(String operatorName, String seed) {
        Function<String, String> op = OPERATORS.get(operatorName);
        return op != null ? op.apply(seed) : seed;
    }

    public static Set<String> operatorNames() {
        return OPERATORS.keySet();
    }
}
