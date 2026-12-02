package Karate.agent;

import Karate.tools.KarataSyntaxDetector;
import Karate.tools.SwaggerBasedValidator;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** A 線檢查找到的問題怎麼分：哪些要修、哪些只記錄，以及程式額外檢查的項目。 */
public final class ScriptFindings {

    /** 整份腳本讀不進去，分不出是哪個 Scenario */
    public static final String WHOLE = "（整份腳本）";
    public static final String BACKGROUND = "Background";

    static final String NO_BACKGROUND = "缺少Background";
    static final String WRONG_CLASS = "斷言類別不對";
    private static final String STATUS_NOT_IN_SWAGGER = "StatusCode不在Swagger中";
    private static final String UNUSED_VARIABLE = "未使用的變數";
    private static final String EXAMPLES_VALUE = "等價劃分-";

    private ScriptFindings() {}

    /** 只記錄、不修的問題：不影響測試，或是合併時會被換掉的模擬參數，或 Swagger 本來就不一定寫滿的狀態碼。 */
    public static boolean recordOnly(String type) {
        return UNUSED_VARIABLE.equals(type) || type.startsWith(EXAMPLES_VALUE) || STATUS_NOT_IN_SWAGGER.equals(type);
    }

    /** 這份腳本要修的問題：語法檢查、Swagger 比對和程式額外檢查的結果，去掉只記錄的。 */
    public static List<KarataSyntaxDetector.Problem> toFix(String script, List<KarataSyntaxDetector.Problem> problems,
                                                           List<SwaggerBasedValidator.ValidationIssue> issues) {
        List<KarataSyntaxDetector.Problem> out = new ArrayList<>();
        for (KarataSyntaxDetector.Problem p : all(script, problems, issues)) if (!recordOnly(p.type)) out.add(p);
        return out;
    }

    /** 只記錄的問題，寫進實驗指標用。 */
    public static List<String> recorded(List<KarataSyntaxDetector.Problem> problems, List<SwaggerBasedValidator.ValidationIssue> issues) {
        List<String> out = new ArrayList<>();
        for (KarataSyntaxDetector.Problem p : problems) if (recordOnly(p.type)) out.add(p.scenarioName + "：" + p.type);
        for (SwaggerBasedValidator.ValidationIssue i : issues) if (recordOnly(i.type)) out.add(i.scenarioName + "：" + i.type);
        return out;
    }

    private static List<KarataSyntaxDetector.Problem> all(String script, List<KarataSyntaxDetector.Problem> problems,
                                                          List<SwaggerBasedValidator.ValidationIssue> issues) {
        List<KarataSyntaxDetector.Problem> out = new ArrayList<>(problems);
        out.addAll(extra(script));
        for (SwaggerBasedValidator.ValidationIssue i : issues)
            out.add(new KarataSyntaxDetector.Problem(i.scenarioIndex, i.scenarioName, i.type, i.description, 0));
        return out;
    }

    /** 語法檢查沒有涵蓋的：少了 Background、正向 Scenario 斷言不是 2xx、負向不是 4xx。 */
    static List<KarataSyntaxDetector.Problem> extra(String script) {
        List<KarataSyntaxDetector.Problem> out = new ArrayList<>();
        if (!script.contains("Background:"))
            out.add(new KarataSyntaxDetector.Problem(-1, BACKGROUND, NO_BACKGROUND, "腳本沒有 Background", 0));
        int index = 0;
        for (ScriptBlocks.Block b : ScriptBlocks.parse(script).blocks()) {
            if (wrongClass(b)) out.add(new KarataSyntaxDetector.Problem(index, b.name(), WRONG_CLASS, "斷言的狀態碼和 Scenario 名稱表示的正向或負向不一致", 0));
            index++;
        }
        return out;
    }

    private static boolean wrongClass(ScriptBlocks.Block b) {
        int expected = expectedClass(b.name());
        var codes = ScriptBlocks.statusCodes(b.text());
        return expected != 0 && !codes.isEmpty() && codes.stream().noneMatch(c -> c / 100 == expected);
    }

    /** 從 Scenario 名稱看預期是正向（2）還是負向（4）；看不出來是 0。 */
    public static int expectedClass(String name) {
        if (name == null) return 0;
        String s = name.toLowerCase(Locale.ROOT);
        for (String k : List.of("invalid", "error", "fail", "negative", "not conform", "above max", "below min", "exceed", "不合法", "錯誤", "負向", "異常"))
            if (s.contains(k)) return 4;
        for (String k : List.of("valid", "success", "positive", "正向", "成功", "合法"))
            if (s.contains(k)) return 2;
        return 0;
    }
}
