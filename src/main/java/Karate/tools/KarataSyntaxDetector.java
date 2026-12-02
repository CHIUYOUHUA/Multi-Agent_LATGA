package Karate.tools;

import java.util.*;
import java.util.regex.*;

/**
 * ════════════════════════════════════════════════════════════════════════════
 * 語法偵測器（增強版 v2.2 - 等價劃分品質偵測）
 * ════════════════════════════════════════════════════════════════════════════
 *
 * 偵測項目：
 * 一、語法格式
 *   1. 拼寫錯誤（關鍵字拼錯）
 *   2. 缺少冒號
 *   3. 引號不成對
 *   4. 空步驟
 *
 * 二、參數錯誤
 *   1. 未定義即使用（<變數> 沒有對應的 def 或 Examples）
 *   2. Examples 與變數不一致
 *   3. 變數命名不合法（空格、特殊符號）
 *   4. ✨ 未使用的變數（def 了但沒用到）
 *   5. ✨ Examples 字串參數未加引號
 *   6. ✨ 參數應該用 <> 但沒有
 *
 * 三、驗證錯誤
 *   1. ✨ 錯用 assert（應該用 match）
 *
 * 五、腳本邏輯錯誤
 *   1. 步驟順序錯誤（Then 在 When 之前）
 *   2. 重複步驟
 *   3. ✨ Java 語法錯誤（增強版）
 *
 * 六、等價劃分品質（v2.2 新增）
 *   1. ✨ Scenario Outline Examples 含引號值（AI 誤用 JS 語法，如 '' 或 'abc'）
 *   2. ✨ Scenario Outline 混合有效/無效輸入但全部斷言相同狀態碼（通常是全 200）
 */
public class KarataSyntaxDetector {

    public static class Problem {
        public final int scenarioIndex;
        public final String scenarioName;
        public final String type;           // 問題類型
        public final String description;
        public final int lineNumber;        // 問題所在行號（相對於 scenario）

        public Problem(int index, String name, String type, String desc, int line) {
            this.scenarioIndex = index;
            this.scenarioName = name;
            this.type = type;
            this.description = desc;
            this.lineNumber = line;
        }

        public Problem(int index, String name, String type, String desc) {
            this(index, name, type, desc, 0);
        }
    }

    public static class DetectionResult {
        public final List<Problem> problems;
        public final int totalScenarios;
        public final Map<String, Integer> problemsByType;

        public DetectionResult(List<Problem> problems, int total) {
            this.problems = problems;
            this.totalScenarios = total;
            this.problemsByType = countByType(problems);
        }

        private Map<String, Integer> countByType(List<Problem> problems) {
            Map<String, Integer> counts = new HashMap<>();
            for (Problem p : problems) {
                counts.put(p.type, counts.getOrDefault(p.type, 0) + 1);
            }
            return counts;
        }
    }

    /**
     * 主要偵測方法
     */
    public DetectionResult detect(String content) {
        List<Problem> problems = new ArrayList<>();
        List<String> scenarios = splitScenarios(content);

        for (int i = 0; i < scenarios.size(); i++) {
            String scenario = blankDocStrings(scenarios.get(i));
            String name = extractName(scenario);

            // ═══ 一、語法格式 ═══
            problems.addAll(detectSpellingErrors(i, name, scenario));
            problems.addAll(detectMissingColons(i, name, scenario));
            problems.addAll(detectUnbalancedQuotes(i, name, scenario));
            problems.addAll(detectEmptySteps(i, name, scenario));
            problems.addAll(detectDoubleQuotedParamValues(i, name, scenario));
            problems.addAll(detectPathParamWithoutQuotes(i, name, scenario));

            // ═══ 二、參數錯誤 ═══
            problems.addAll(detectUndefinedVariables(i, name, scenario));
            problems.addAll(detectExamplesMismatch(i, name, scenario));
            problems.addAll(detectInvalidVariableNames(i, name, scenario));

            // ✨ 新增：參數錯誤檢測
            problems.addAll(detectUnusedVariables(i, name, scenario));
            problems.addAll(detectUnquotedExamplesParams(i, name, scenario));
            problems.addAll(detectMissingAngleBrackets(i, name, scenario));

            // ═══ 三、驗證錯誤 ═══
            // ✨ 新增：驗證方法檢測
            problems.addAll(detectWrongAssertUsage(i, name, scenario));

            // ═══ 五、腳本邏輯錯誤 ═══
            problems.addAll(detectStepOrderErrors(i, name, scenario));
            problems.addAll(detectDuplicateSteps(i, name, scenario));
            problems.addAll(detectJavaSyntax(i, name, scenario));

            // ✨ 新增：增強的邏輯檢測
            problems.addAll(detectEnhancedJavaSyntax(i, name, scenario));

            // ═══ 六、等價劃分品質（v2.2）═══
            problems.addAll(detectExamplesQuotedValues(i, name, scenario));
            problems.addAll(detectOutlineUniformStatusCode(i, name, scenario));
        }

        return new DetectionResult(problems, scenarios.size());
    }

    /** """ 區塊是資料（例如 request body），不是步驟：內容換成空行，行號不變。 */
    private String blankDocStrings(String scenario) {
        StringBuilder out = new StringBuilder();
        boolean inDoc = false;
        for (String line : scenario.split("\\R", -1)) {
            boolean fence = line.trim().startsWith("\"\"\"");
            if (fence) inDoc = !inDoc;
            if (!fence && !inDoc) out.append(line);
            out.append("\n");
        }
        return out.toString();
    }

    // ════════════════════════════════════════════════════════════════════════
    // 一、語法格式偵測
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 1. 偵測拼寫錯誤（關鍵字拼錯）
     */
    private List<Problem> detectSpellingErrors(int idx, String name, String scenario) {
        List<Problem> problems = new ArrayList<>();
        // 只比對 Gherkin 關鍵字：短符號（{、}、]）和 set、get 這類字離 * 或 def 很近，但不是拼錯
        Set<String> validKeywords = new HashSet<>(Arrays.asList(
                "Feature", "Background", "Scenario",
                "Given", "When", "Then", "And", "But", "Examples"
        ));

        String[] lines = scenario.split("\\R");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty() || line.startsWith("#")) continue;

            String firstWord = line.split("\\s+")[0].replaceAll(":$", "");

            // 檢查是否為拼錯的關鍵字（編輯距離 <= 2）
            if (!validKeywords.contains(firstWord) && firstWord.matches("[A-Za-z]{3,}")) {
                String closest = findClosest(firstWord, validKeywords);
                if (closest != null) {
                    problems.add(new Problem(idx, name, "拼寫錯誤",
                            String.format("'%s' 可能是 '%s' 的拼寫錯誤", firstWord, closest), i + 1));
                }
            }
        }

        return problems;
    }

    /**
     * 2. 偵測缺少冒號
     */
    private List<Problem> detectMissingColons(int idx, String name, String scenario) {
        List<Problem> problems = new ArrayList<>();
        String[] lines = scenario.split("\\R");

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();

            // 檢查 Feature/Scenario/Background/Examples 後是否有冒號
            if (line.matches("^(Feature|Scenario|Scenario Outline|Background|Examples)\\s+\\w.*") &&
                    !line.contains(":")) {
                problems.add(new Problem(idx, name, "缺少冒號",
                        "'" + line.split("\\s+")[0] + "' 後缺少冒號", i + 1));
            }
        }

        return problems;
    }

    /**
     * 3. 偵測引號不成對
     */
    private List<Problem> detectUnbalancedQuotes(int idx, String name, String scenario) {
        List<Problem> problems = new ArrayList<>();
        String[] lines = scenario.split("\\R");

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();

            // 標題、註解、表格裡的撇號是一般文字（user's pet、O'Brien），不是字串
            if (line.startsWith("#") || line.startsWith("|") || line.startsWith("Scenario")) continue;

            // 檢查單引號
            if (countChar(line, '\'') % 2 != 0) {
                problems.add(new Problem(idx, name, "引號不成對",
                        "單引號 ' 不成對", i + 1));
            }

            // 檢查雙引號
            if (countChar(line, '"') % 2 != 0) {
                problems.add(new Problem(idx, name, "引號不成對",
                        "雙引號 \" 不成對", i + 1));
            }
        }

        return problems;
    }

    /**
     * 4. 偵測空步驟
     */
    private List<Problem> detectEmptySteps(int idx, String name, String scenario) {
        List<Problem> problems = new ArrayList<>();
        String[] lines = scenario.split("\\R");

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();

            // 檢查 Given/When/Then 後是否有內容
            if (line.matches("^(Given|When|Then|And|But)\\s*$")) {
                problems.add(new Problem(idx, name, "空步驟",
                        "步驟沒有內容", i + 1));
            }
        }

        return problems;
    }

    /**
     * 5. 偵測步驟行中雙單引號包覆的參數值（''value''）。
     *
     * Karate 把 param 值送 GraalVM JS eval，''CA-ON'' 解析為兩個空字串夾識別碼
     * → SyntaxError: Expected ; but found CA
     */
    private List<Problem> detectDoubleQuotedParamValues(int idx, String name, String scenario) {
        List<Problem> problems = new ArrayList<>();
        String[] lines = scenario.split("\\R");
        Pattern doubleQuote = Pattern.compile("=\\s*''([^']+)''");

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (!line.matches("^(Given|When|Then|And|But|\\*)\\s+.*")
                    && !line.matches("^(param|request|header|path|url|set|def)\\s+.*")) continue;

            Matcher m = doubleQuote.matcher(line);
            while (m.find()) {
                String inner = m.group(1);
                problems.add(new Problem(idx, name, "雙單引號參數值",
                        "步驟行的參數值 ''" + inner + "'' 使用了雙層單引號（JavaScript 語法）。" +
                                "Karate 會將整個值送 JS eval，導致 SyntaxError。" +
                                (inner.matches("-?\\d+(\\.\\d+)?")
                                        ? "此值為數字，請直接去掉所有引號：" + inner + "。"
                                        : "此值為字串，請改為單層引號 '" + inner + "'。"),
                        i + 1));
            }
        }
        return problems;
    }

    /**
     * 6. 偵測 path 步驟中 Scenario Outline 參數佔位符 &lt;paramName&gt; 未加引號。
     *
     * 整條路徑是一個字串（path '/resources/&lt;id&gt;/images'）是正確寫法，不是這裡要抓的。
     * 問題：LLM 生成 path 步驟時寫成
     *   Given path 'resource', &lt;id&gt;, 'images'
     * Karate 執行 Outline 時把 &lt;id&gt; 代換為裸識別碼（如 value1），
     * GraalVM JS 引擎把它當 JavaScript 變數 → ReferenceError: "value1" is not defined。
     *
     * 正確寫法：
     *   Given path '/resources/&lt;id&gt;/images'
     *
     * 此錯誤在 Dry Run 不一定能抓到（是 runtime 評估錯誤），
     * 必須在 Stage 1 靜態偵測並修正。
     */
    private List<Problem> detectPathParamWithoutQuotes(int idx, String name, String scenario) {
        List<Problem> problems = new ArrayList<>();
        if (!scenario.contains("Scenario Outline")) return problems;

        String[] lines = scenario.split("\\R");
        // 匹配 path 步驟行
        Pattern pathStepPat = Pattern.compile(
                "^(Given|When|Then|And|But|\\*)\\s+path\\s+(.+)$");
        // 找引號外面的 <paramName>
        Pattern unquotedParam = Pattern.compile("<(\\w+)>");

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            Matcher stepM = pathStepPat.matcher(line);
            if (!stepM.find()) continue;

            String pathArgs = stepM.group(2).replaceAll("'[^']*'|\"[^\"]*\"", "");
            Matcher paramM = unquotedParam.matcher(pathArgs);
            while (paramM.find()) {
                String paramName = paramM.group(1);
                problems.add(new Problem(idx, name, "path參數缺少引號",
                        "path 步驟的佔位符 <" + paramName + "> 沒有用單引號包覆。" +
                                "Karate 代入 Examples 值後變成裸識別碼，" +
                                "GraalVM JS 引擎拋出 ReferenceError: \"" + paramName + "\" is not defined。" +
                                "請把整條路徑寫成一個字串，例如 path '/prefix/<" + paramName + ">'。",
                        i + 1));
            }
        }
        return problems;
    }

    /**
     * 1. 偵測未定義即使用
     */
    private List<Problem> detectUndefinedVariables(int idx, String name, String scenario) {
        List<Problem> problems = new ArrayList<>();

        Set<String> headers = extractHeaders(scenario);
        Pattern varPattern = Pattern.compile("<(\\w+)>");
        Matcher matcher = varPattern.matcher(scenario);

        while (matcher.find()) {
            String var = matcher.group(1);
            if (!headers.contains(var)) {
                problems.add(new Problem(idx, name, "未定義變數",
                        "變數 <" + var + "> 未在 Examples 中定義"));
            }
        }

        return problems;
    }

    /**
     * 2. 偵測 Examples 與變數不一致
     */
    private List<Problem> detectExamplesMismatch(int idx, String name, String scenario) {
        List<Problem> problems = new ArrayList<>();

        if (scenario.contains("Scenario Outline") && !scenario.contains("Examples:")) {
            problems.add(new Problem(idx, name, "缺少Examples",
                    "Scenario Outline 缺少 Examples 表格"));
        }

        return problems;
    }

    /**
     * 3. 偵測變數命名不合法
     */
    private List<Problem> detectInvalidVariableNames(int idx, String name, String scenario) {
        List<Problem> problems = new ArrayList<>();
        String[] lines = scenario.split("\\R");

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();

            // 檢查 def 語句中的變數名
            Matcher defMatcher = Pattern.compile("def\\s+(\\S+)\\s*=").matcher(line);
            if (defMatcher.find()) {
                String varName = defMatcher.group(1);

                // 檢查是否包含空格
                if (varName.contains(" ")) {
                    problems.add(new Problem(idx, name, "變數命名不合法",
                            "變數名 '" + varName + "' 包含空格", i + 1));
                }

                // 檢查是否包含特殊符號（除了底線）
                if (varName.matches(".*[^a-zA-Z0-9_].*")) {
                    problems.add(new Problem(idx, name, "變數命名不合法",
                            "變數名 '" + varName + "' 包含特殊符號", i + 1));
                }

                // 檢查是否以數字開頭
                if (varName.matches("^\\d.*")) {
                    problems.add(new Problem(idx, name, "變數命名不合法",
                            "變數名 '" + varName + "' 以數字開頭", i + 1));
                }
            }
        }

        return problems;
    }

    /**
     * ✨ 4. 偵測未使用的變數（def 了但沒用到）
     */
    private List<Problem> detectUnusedVariables(int idx, String name, String scenario) {
        List<Problem> problems = new ArrayList<>();

        // 提取所有 def 定義的變數
        Map<String, Integer> definedVars = new HashMap<>();
        Pattern defPattern = Pattern.compile("^\\s*\\*?\\s*def\\s+(\\w+)\\s*=", Pattern.MULTILINE);
        Matcher defMatcher = defPattern.matcher(scenario);

        while (defMatcher.find()) {
            String varName = defMatcher.group(1);
            definedVars.put(varName, 0); // 初始化使用次數為 0
        }

        // 檢查每個變數是否被引用
        for (String varName : definedVars.keySet()) {
            // 使用更精準的 pattern，排除 def 定義那一行
            String[] lines = scenario.split("\\R");
            int usageCount = 0;

            for (String line : lines) {
                // 跳過 def 定義行
                if (line.trim().matches("^\\*?\\s*def\\s+" + varName + "\\s*=.*")) {
                    continue;
                }

                // 檢查是否使用了這個變數
                if (line.contains(varName)) {
                    usageCount++;
                    break; // 只要找到一次使用就夠了
                }
            }

            // 如果沒有被使用，標記為問題
            if (usageCount == 0) {
                problems.add(new Problem(idx, name, "未使用的變數",
                        "變數 '" + varName + "' 定義了但從未使用，建議刪除"));
            }
        }

        return problems;
    }

    /**
     * ✨ 5. 偵測 Examples 字串參數未加引號
     */
    private List<Problem> detectUnquotedExamplesParams(int idx, String name, String scenario) {
        List<Problem> problems = new ArrayList<>();

        // 只檢查 Scenario Outline
        if (!scenario.contains("Scenario Outline")) {
            return problems;
        }

        // 提取 Examples 欄位
        Set<String> examplesColumns = extractHeaders(scenario);

        // 檢查每個參數的使用
        String[] lines = scenario.split("\\R");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();

            for (String paramName : examplesColumns) {
                // 檢查是否有 = <paramName> 但沒有引號
                // 正確：def username = '<user>'
                // 錯誤：def username = <user>
                Pattern wrongPattern = Pattern.compile("=\\s*<" + Pattern.quote(paramName) + ">(?!')");
                if (wrongPattern.matcher(line).find()) {
                    problems.add(new Problem(idx, name, "參數未加引號",
                            "參數 <" + paramName + "> 使用時應該加引號：'<" + paramName + ">'", i + 1));
                }
            }
        }

        return problems;
    }

    /**
     * ✨ 6. 偵測參數應該用 <> 但沒有
     */
    private List<Problem> detectMissingAngleBrackets(int idx, String name, String scenario) {
        List<Problem> problems = new ArrayList<>();

        if (!scenario.contains("Scenario Outline") || !scenario.contains("Examples:")) {
            return problems;
        }

        // 提取 Examples 欄位
        Set<String> examplesColumns = extractHeaders(scenario);

        // 檢查步驟中是否直接使用了 Examples 欄位名（沒加 <>）
        String[] lines = scenario.split("\\R");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();

            // 跳過 Examples 表格部分
            if (line.startsWith("|") || line.startsWith("Examples:")) {
                continue;
            }

            for (String columnName : examplesColumns) {
                // 檢查是否直接使用欄位名（沒有 <>）
                // 錯誤：def username = userId
                // 正確：def username = '<userId>'
                Pattern directUsagePattern = Pattern.compile("=\\s*" + Pattern.quote(columnName) + "(?![>\\w])");
                if (directUsagePattern.matcher(line).find()) {
                    problems.add(new Problem(idx, name, "缺少角括號",
                            "參數 '" + columnName + "' 應該使用 '<" + columnName + ">'", i + 1));
                }
            }
        }

        return problems;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 三、驗證錯誤偵測
    // ════════════════════════════════════════════════════════════════════════

    /**
     * ✨ 1. 偵測錯用 assert（應該用 match）
     */
    private List<Problem> detectWrongAssertUsage(int idx, String name, String scenario) {
        List<Problem> problems = new ArrayList<>();
        String[] lines = scenario.split("\\R");

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();

            // 檢測 assert response.xxx 的模式
            if (line.matches(".*\\bassert\\s+response\\..*")) {
                problems.add(new Problem(idx, name, "錯用assert",
                        "使用 'assert response.' 驗證回應，建議改用 'match'", i + 1));
            }

            // 檢測其他常見的 assert 誤用
            if (line.matches(".*\\bassert\\s+\\w+\\s*(==|!=).*")) {
                problems.add(new Problem(idx, name, "應該用match",
                        "在 Karate 中應使用 'match' 而非 'assert' 進行驗證", i + 1));
            }
        }

        return problems;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 五、腳本邏輯錯誤偵測
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 1. 偵測步驟順序錯誤
     */
    private List<Problem> detectStepOrderErrors(int idx, String name, String scenario) {
        List<Problem> problems = new ArrayList<>();
        String[] lines = scenario.split("\\R");

        boolean hasGiven = false;
        boolean hasWhen = false;
        boolean hasThen = false;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();

            if (line.startsWith("Given") || line.startsWith("* Given")) {
                hasGiven = true;
                // Then 之後的 Given 是下一次呼叫（串接呼叫），不是順序錯誤
                if (hasThen) {
                    hasWhen = false;
                    hasThen = false;
                } else if (hasWhen) {
                    problems.add(new Problem(idx, name, "步驟順序錯誤",
                            "Given 應該在 When/Then 之前", i + 1));
                }
            } else if (line.startsWith("When") || line.startsWith("* When")) {
                hasWhen = true;
                if (hasThen) {
                    problems.add(new Problem(idx, name, "步驟順序錯誤",
                            "When 應該在 Then 之前", i + 1));
                }
            } else if (line.startsWith("Then") || line.startsWith("* Then")) {
                hasThen = true;
                if (!hasWhen) {
                    problems.add(new Problem(idx, name, "步驟順序錯誤",
                            "Then 必須在 When 之後", i + 1));
                }
            }
        }

        return problems;
    }

    /**
     * 2. 偵測重複步驟
     */
    private List<Problem> detectDuplicateSteps(int idx, String name, String scenario) {
        List<Problem> problems = new ArrayList<>();
        String[] lines = scenario.split("\\R");

        String previousStep = null;
        int previousLine = 0;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();

            if (line.matches("^(Given|When|Then|And|But|\\*)\\s+.*")) {
                if (line.equals(previousStep)) {
                    problems.add(new Problem(idx, name, "重複步驟",
                            String.format("與行 %d 重複", previousLine), i + 1));
                }
                previousStep = line;
                previousLine = i + 1;
            }
        }

        return problems;
    }

    /**
     * 3. 偵測 Java 語法錯誤
     */
    private List<Problem> detectJavaSyntax(int idx, String name, String scenario) {
        List<Problem> problems = new ArrayList<>();
        String[] lines = scenario.split("\\R");

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();

            // 檢查 new 關鍵字
            if (line.contains(" new ") &&
                    (line.contains("HashMap") || line.contains("ArrayList"))) {
                problems.add(new Problem(idx, name, "Java語法錯誤",
                        "使用了 Java 的 new 關鍵字，應使用 JSON 語法 {} 或 []", i + 1));
            }

            // 檢查類型宣告
            if (line.matches(".*def\\s+\\w+\\s*:\\s*\\w+.*")) {
                problems.add(new Problem(idx, name, "Java語法錯誤",
                        "使用了類型宣告，Karate 不需要類型", i + 1));
            }
        }

        return problems;
    }

    /**
     * ✨ 4. 偵測增強的 Java 語法錯誤
     */
    private List<Problem> detectEnhancedJavaSyntax(int idx, String name, String scenario) {
        List<Problem> problems = new ArrayList<>();
        String[] lines = scenario.split("\\R");

        // Java 語法關鍵字清單
        String[] javaSyntaxPatterns = {
                "\\bfor\\s*\\(",           // for loop
                "\\bwhile\\s*\\(",         // while loop
                "\\bif\\s*\\(",            // if statement
                "\\belse\\s*\\{",          // else block
                "\\bclass\\s+\\w+",        // class declaration
                "\\bpublic\\s+",           // public keyword
                "\\bprivate\\s+",          // private keyword
                "\\bprotected\\s+",        // protected keyword
                "\\bstatic\\s+",           // static keyword
                "\\breturn\\s+",           // return statement
                "\\bvoid\\s+",             // void type
                "\\.length\\(\\)",         // .length()
                "System\\.out\\.println"   // System.out.println
        };

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();

            // 註解不是程式；* if (...) 和 * def f = function(){ return ... } 都是合法的 Karate
            // Scenario 名稱和 Examples 的值是文字，例如 "Retrieve a public url" 不是 Java
            if (line.startsWith("#") || line.startsWith("|") || line.matches("^(Scenario|Feature|Background|Examples)\\b.*")
                    || line.matches("^(\\*|Given|When|Then|And|But)\\s+(if|def|eval)\\b.*")) continue;

            for (String pattern : javaSyntaxPatterns) {
                if (line.matches(".*" + pattern + ".*")) {
                    problems.add(new Problem(idx, name, "檢測到Java語法",
                            "檢測到 Java 語法，Karate 不支援 Java 代碼，請使用 Karate 原生語法", i + 1));
                    break; // 每行只報告一次
                }
            }
        }

        return problems;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 工具方法
    // ════════════════════════════════════════════════════════════════════════

    private List<String> splitScenarios(String content) {
        List<String> scenarios = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inScenario = false;

        for (String line : content.split("\\R")) {
            if (line.trim().startsWith("Scenario")) {
                if (inScenario) scenarios.add(current.toString());
                current = new StringBuilder();
                inScenario = true;
            }
            if (inScenario) current.append(line).append("\n");
        }
        if (current.length() > 0) scenarios.add(current.toString());
        return scenarios;
    }

    private String extractName(String scenario) {
        Pattern p = Pattern.compile("Scenario(?:\\s+Outline)?:\\s*(.+)");
        Matcher m = p.matcher(scenario);
        return m.find() ? m.group(1).trim() : "Unknown";
    }

    private Set<String> extractHeaders(String scenario) {
        Set<String> headers = new HashSet<>();
        boolean inExamples = false;
        for (String line : scenario.split("\\R")) {
            String trim = line.trim();
            if (trim.startsWith("Examples:")) inExamples = true;
            else if (inExamples && trim.startsWith("|")) {
                for (String cell : trim.split("\\|")) {
                    String h = cell.trim().replaceAll("<|>", "");
                    if (!h.isEmpty()) headers.add(h);
                }
                break;
            }
        }
        return headers;
    }

    /**
     * 找最接近的關鍵字（編輯距離 <= 2）
     */
    private String findClosest(String word, Set<String> keywords) {
        String closest = null;
        int minDist = Integer.MAX_VALUE;

        for (String keyword : keywords) {
            int dist = levenshteinDistance(word.toLowerCase(), keyword.toLowerCase());
            if (dist > 0 && dist <= 2 && dist < minDist) {
                closest = keyword;
                minDist = dist;
            }
        }

        return closest;
    }

    /**
     * 計算編輯距離
     */
    private int levenshteinDistance(String s1, String s2) {
        int[][] dp = new int[s1.length() + 1][s2.length() + 1];

        for (int i = 0; i <= s1.length(); i++) dp[i][0] = i;
        for (int j = 0; j <= s2.length(); j++) dp[0][j] = j;

        for (int i = 1; i <= s1.length(); i++) {
            for (int j = 1; j <= s2.length(); j++) {
                int cost = s1.charAt(i - 1) == s2.charAt(j - 1) ? 0 : 1;
                dp[i][j] = Math.min(
                        Math.min(dp[i - 1][j] + 1, dp[i][j - 1] + 1),
                        dp[i - 1][j - 1] + cost
                );
            }
        }

        return dp[s1.length()][s2.length()];
    }

    /**
     * 計算字元出現次數
     */
    private int countChar(String text, char c) {
        int count = 0;
        for (char ch : text.toCharArray()) {
            if (ch == c) count++;
        }
        return count;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 六、等價劃分品質偵測（v2.2）
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 偵測 Scenario Outline 的 Examples 表格中含有引號包覆的值。
     *
     * 問題：AI 有時把 JavaScript 字串語法（'' 或 'abc'）誤用在 Examples 表格，
     * 例如：
     *   | resource     |
     *   | ''        |   ← Karate 代入後 URL 變成 /resource/''/images → URL 語法錯誤
     *   | '123!@#'  |   ← 實際代入的是 '123!@#' 而不是 123!@#
     *
     * 修正方向（回報給 LLM）：
     *   - 空值 '' 改為獨立 Scenario，直接組裝完整 URL 並斷言 404
     *   - 'abc' 去掉引號直接寫 abc
     */
    private List<Problem> detectExamplesQuotedValues(int idx, String name, String scenario) {
        List<Problem> problems = new ArrayList<>();
        if (!scenario.contains("Scenario Outline")) return problems;

        String[] lines = scenario.split("\\R");
        boolean inExamples = false;
        boolean headerSeen = false;
        int lineNum = 0;

        for (String line : lines) {
            lineNum++;
            String t = line.trim();

            if (t.startsWith("Examples:")) {
                inExamples = true;
                headerSeen = false;
                continue;
            }
            if (inExamples && !t.isEmpty() && !t.startsWith("|")) {
                inExamples = false;
                headerSeen = false;
            }
            if (!inExamples || !t.startsWith("|")) continue;

            if (!headerSeen) {
                headerSeen = true;  // 第一列是欄位宣告列，跳過
                continue;
            }

            // 偵測資料列中需要轉成空格子的儲存格
            String[] cells = t.split("\\|");
            for (int ci = 1; ci < cells.length - 1; ci++) {
                String cell = cells[ci].trim();

                // ── 空白/引號變體：全部改成空格子 ──
                // 涵蓋：''  " "  "' '"  ' '  以及任意引號包覆後內容全為空白的情況
                if (isEffectivelyEmptyCell(cell)) {
                    problems.add(new Problem(idx, name,
                            "等價劃分-空值參數",
                            "Examples 表格第 " + lineNum + " 行的值 [" + cell + "] 實質上是空白，" +
                                    "代入路徑或參數後會讓請求壞掉。" +
                                    "請填入具體的值（不加引號）；要測缺少參數的情況請另外寫一個 Scenario。",
                            lineNum));
                    // ── 有內容但帶引號：去掉引號 ──
                } else if (cell.startsWith("'") && cell.endsWith("'") && cell.length() >= 2) {
                    String inner = cell.substring(1, cell.length() - 1);
                    problems.add(new Problem(idx, name,
                            "等價劃分-引號值",
                            "Examples 表格第 " + lineNum + " 行的值 " + cell +
                                    " 帶有多餘的單引號（JavaScript 語法）。" +
                                    "Karate 會將引號原樣代入參數，導致實際測試值為 " + cell + " 而非 " +
                                    inner + "。請去掉引號，直接寫裸值 " + inner + "。",
                            lineNum));
                } else if (cell.startsWith("\"") && cell.endsWith("\"") && cell.length() >= 2) {
                    String inner = cell.substring(1, cell.length() - 1).trim();
                    if (!inner.isEmpty()) {
                        problems.add(new Problem(idx, name,
                                "等價劃分-引號值",
                                "Examples 表格第 " + lineNum + " 行的值 " + cell +
                                        " 帶有多餘的雙引號。" +
                                        "Karate 會將引號原樣代入參數，導致實際測試值為 " + cell + " 而非 " +
                                        inner + "。請去掉引號，直接寫裸值 " + inner + "。",
                                lineNum));
                    }
                }
            }
        }
        return problems;
    }

    /**
     * 偵測 Scenario Outline 混合有效/無效輸入但所有 Examples 列斷言相同狀態碼。
     *
     * 問題：AI 生成等價劃分時，常常對所有測試列（包含無效輸入）都斷言 status 200，
     * 這表示負向測試沒有真正在驗證錯誤行為。
     *
     * 觸發條件（同時滿足）：
     *   1. 是 Scenario Outline
     *   2. 狀態碼斷言為固定值（Then status 200 / Then match responseStatus == 200）
     *   3. Examples 裡至少一列看起來是無效輸入：
     *      - 空值或 ''
     *      - 含特殊字元（!@#$ 等）
     *      - 含 "invalid" 字樣
     *
     * 修正方向（回報給 LLM）：
     *   - 將 Scenario Outline 拆成兩個：正向（status 200）和負向（status 4xx）
     *   - 兩個 Outline 各自使用自己類別的狀態碼全集（見 StatusSets）
     */
    private List<Problem> detectOutlineUniformStatusCode(int idx, String name, String scenario) {
        List<Problem> problems = new ArrayList<>();
        if (!scenario.contains("Scenario Outline")) return problems;

        String[] lines = scenario.split("\\R");

        // 找狀態碼斷言行
        boolean hasFixedStatusAssertion = false;
        int assertedStatus = -1;
        for (String line : lines) {
            String t = line.trim();
            Matcher m200 = Pattern.compile("Then\\s+status\\s+(\\d+)").matcher(t);
            if (m200.find() && !t.contains("<")) {
                hasFixedStatusAssertion = true;
                assertedStatus = Integer.parseInt(m200.group(1));
                break;
            }
            Matcher mMatch = Pattern.compile("match\\s+responseStatus\\s*==\\s*(\\d+)").matcher(t);
            if (mMatch.find() && !t.contains("<")) {
                hasFixedStatusAssertion = true;
                assertedStatus = Integer.parseInt(mMatch.group(1));
                break;
            }
        }
        if (!hasFixedStatusAssertion) return problems;  // 已有動態斷言，不偵測
        if (assertedStatus >= 300) return problems;     // 斷言本來就是錯誤碼，無效輸入配 4xx 是對的

        // 收集 Examples 資料列的值
        boolean inExamples = false;
        boolean headerSeen = false;
        List<String> invalidValues = new ArrayList<>();
        int lineNum = 0;

        for (String line : lines) {
            lineNum++;
            String t = line.trim();
            if (t.startsWith("Examples:")) { inExamples = true; headerSeen = false; continue; }
            if (inExamples && !t.isEmpty() && !t.startsWith("|")) { inExamples = false; continue; }
            if (!inExamples || !t.startsWith("|")) continue;
            if (!headerSeen) { headerSeen = true; continue; }

            // 取第一個欄位的值判斷是否為無效輸入
            String[] cells = t.split("\\|");
            String val = cells.length > 1 ? cells[1].trim() : "";
            // 去掉引號再判斷
            if (val.startsWith("'") && val.endsWith("'") && val.length() >= 2)
                val = val.substring(1, val.length() - 1);

            if (looksLikeInvalidInput(val)) {
                invalidValues.add(val.isEmpty() ? "(空字串)" : val);
            }
        }

        if (!invalidValues.isEmpty()) {
            problems.add(new Problem(idx, name,
                    "等價劃分-狀態碼未區分",
                    "Scenario Outline 對所有 Examples 列（包含無效輸入）統一斷言 status " + assertedStatus +
                            "，無效輸入包括：" + String.join("、", invalidValues) + "。" +
                            "這些無效輸入預期應回傳 4xx（空字串/不存在的值→404，特殊字元→400），" +
                            "而非 " + assertedStatus + "。" +
                            "請將此 Scenario Outline 拆成兩個：" +
                            "（1）正向 Outline：只放有效輸入，斷言 Then " + StatusSets.POSITIVE_MATCH + "；" +
                            "（2）負向 Outline：只放無效輸入，斷言 Then " + StatusSets.NEG_4XX_MATCH + "。"));
        }

        return problems;
    }

    /**
     * 判斷 Examples 儲存格的值是否「實質上是空白」。
     *
     * 涵蓋所有 AI 可能生成的空白變體：
     *   ''      → 單引號空字串
     *   " "     → 雙引號包空白
     *   "' '"   → 雙引號包單引號加空白
     *   ' '     → 單引號包空白
     *   以及任意引號組合，去掉引號後內容全為空白
     */
    private boolean isEffectivelyEmptyCell(String cell) {
        if (cell == null || cell.isEmpty()) return true;
        // 去掉最外層的單引號或雙引號後，內容全為空白（含空字串）
        String inner = cell;
        // 剝掉單引號
        if (inner.startsWith("'") && inner.endsWith("'") && inner.length() >= 2)
            inner = inner.substring(1, inner.length() - 1);
        // 剝掉雙引號
        if (inner.startsWith("\"") && inner.endsWith("\"") && inner.length() >= 2)
            inner = inner.substring(1, inner.length() - 1);
        // 再剝一層（處理 "' '" 這種雙層情況）
        if (inner.startsWith("'") && inner.endsWith("'") && inner.length() >= 2)
            inner = inner.substring(1, inner.length() - 1);
        // 去掉所有引號後若全為空白，視為空值
        return inner.trim().isEmpty();
    }

    /**
     * 判斷 Examples 儲存格的值是否看起來像無效輸入。
     * 用於 detectOutlineUniformStatusCode 的判斷依據。
     */
    private boolean looksLikeInvalidInput(String val) {
        if (val == null || val.isEmpty()) return true;
        // 引號包覆的空白變體（'' / " " / "' '" / ' ' 等）
        if (isEffectivelyEmptyCell(val)) return true;
        // 含特殊字元
        if (val.matches(".*[!@#$%^&*+=<>?]+.*")) return true;
        // 含 invalid 字樣
        if (val.toLowerCase().contains("invalid")) return true;
        // 超長（>50 字元）
        if (val.length() > 50) return true;
        return false;
    }
}