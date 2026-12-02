package Karate.tools;

import java.util.*;
import java.util.regex.*;

/**
 * ════════════════════════════════════════════════════════════════════════════
 * Karate 腳本自動修正工具 - v4.2（非法 match 語法修正 + 表格欄位補齊）
 * ════════════════════════════════════════════════════════════════════════════
 *
 * 解決的問題（與原版完全相同）：
 * 【一、語法格式】
 *   - 分隔線亂碼（--- content ---）→ 刪除
 *   - 三引號/區塊註解（""" /* ）→ 刪除
 *   - 錯誤註解格式（// → #）
 *   - Examples 表格內的行尾 # 註解 → 清除
 *   - 縮排不一致 → 統一
 *   - 多餘空行 → 壓縮
 *   - 空步驟（def 後無值）→ 補值或刪除
 *   - Outline 缺 Examples → 刪除整個 Scenario
 *   - 表格列數不一致 → 修剪
 * 【二、參數錯誤】
 *   - 未使用的 def 變數 → 刪除
 *   - 步驟中缺少 <> 的參數 → 補上
 * 【五、腳本邏輯】
 *   - 連續重複的步驟 → 刪除
 *
 * ─────────────────────────────────────────────────────────────────────────
 * Bug 修正清單（v4 原有）：
 *
 *   ✅ BugA  fixCommentFormat 不再刪除 * url / * configure 等 Karate 步驟行
 *   ✅ BugB  splitScenarioBlocks 不再讓「空行」清掉 pendingComments
 *   ✅ Bug1/2 isScenarioDeclaration() 正確識別 #NNN Scenario Outline: 格式
 *   ✅ Bug3  removeUnusedVariables 使用 word boundary (\\b) 精確比對
 *   ✅ Bug4  fixDefStatement 只在 rhs 真正為空時才動作
 *   ✅ Bug5  Examples 狀態在遇到非 | 開頭的非空行時立刻重置
 *   ✅ Bug6  cleanStepInlineComments 不刪整行純 # 開頭的行
 *
 * Bug 修正清單（v4.1 新增）：
 *
 *   ✅ Bug7  processOneScenario 的觸發條件補上 "* def" 格式：
 *            原版條件 t.startsWith("def ") || t.matches("(Given\\s+)?def\\s+.*")
 *            無法匹配最常見的 Karate 寫法 "* def varName = value"（trim 後開頭是 *）。
 *            修正後統一使用 isDefStatement() 方法，涵蓋所有合法格式：
 *              · def varName = ...
 *              · * def varName = ...
 *              · Given def varName = ...
 *
 *   ✅ Bug8  fixLog 改為 ThreadLocal<List<String>>，防止 Stage 2 parallel(4) 執行時
 *            多個 thread 同時呼叫 fixKarateScript() 造成 race condition。
 * ════════════════════════════════════════════════════════════════════════════
 */
public class KarateScriptFixer {

    // ✅ Bug8：改用 ThreadLocal，Stage 2 parallel(4) 多 thread 並發時不會 race condition
    private final ThreadLocal<List<String>> fixLogLocal =
            ThreadLocal.withInitial(ArrayList::new);

    // ════════════════════════════════════════════════════════════════════════
    // 輔助：Scenario 宣告行 / def 語句判斷
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 判斷一行（已 trim）是否為 Scenario 宣告行。
     * 支援格式：
     *   Scenario: 名稱
     *   Scenario Outline: 名稱
     *   #001 Scenario: 名稱
     *   #001 Scenario Outline: 名稱
     */
    private static boolean isScenarioDeclaration(String trimmed) {
        return trimmed.matches("(#\\d+\\s+)?Scenario(\\s+Outline)?:.*");
    }

    /**
     * 判斷一行（已 trim）是否為 def 語句。
     *
     * ✅ Bug7：補上 "* def" 格式，涵蓋所有合法寫法：
     *   · def varName = ...
     *   · * def varName = ...
     *   · Given def varName = ...
     */
    private static boolean isDefStatement(String trimmed) {
        return trimmed.startsWith("def ")
                || trimmed.matches("\\*\\s+def\\s+.*")
                || trimmed.matches("Given\\s+def\\s+.*");
    }

    // ════════════════════════════════════════════════════════════════════════
    // 修正結果封裝
    // ════════════════════════════════════════════════════════════════════════

    public static class FixResult {
        private final String fixedContent;
        private final boolean success;
        private final List<String> appliedFixes;

        public FixResult(String content, boolean success, List<String> fixes) {
            this.fixedContent = content;
            this.success      = success;
            this.appliedFixes = fixes;
        }

        public String getFixedContent()       { return fixedContent; }
        public boolean isSuccess()            { return success; }
        public List<String> getAppliedFixes() { return appliedFixes; }
        public int getFixCount()              { return appliedFixes.size(); }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 主流程：三步驟
    // ════════════════════════════════════════════════════════════════════════

    public FixResult fixKarateScript(String content) {
        return fixKarateScript(content, true);
    }

    /**
     * ✅ 新增：加一個開關，讓呼叫端決定要不要套用「名稱語義翻轉」規則
     * （fixPartialStatusMatch 裡的 Step 3 / fixBlockAssertionByName）。
     *
     * 背景：Step 3 純粹看 Scenario 名稱裡有沒有 "invalid"/"error"/"fail" 這類字眼，
     * 完全不管真實 HTTP 回應是什麼，在 Phase 1（還沒有真實探測結果時）是合理的
     * 保險機制。但在 Stage 2，LLM 剛根據真實 HttpProbe 證據把某個 Scenario 的
     * 斷言改成符合實際回應（例如某個 API 對畸形輸入其實回 200，不是預期的 4xx），
     * 如果緊接著又跑這個名稱翻轉規則，會把剛修好的、有真實證據支持的斷言
     * 強制翻回去，導致同一個問題無限循環、Remaining 收斂不了。
     *
     * @param applyNameBasedAssertionFlip false = 跳過 Step 3，保留呼叫端（例如
     *                                    根據真實探測結果）已經決定好的斷言方向
     */
    public FixResult fixKarateScript(String content, boolean applyNameBasedAssertionFlip) {
        applyNameBasedAssertionFlipLocal.set(applyNameBasedAssertionFlip);
        try {
            return fixKarateScriptInternal(content);
        } finally {
            applyNameBasedAssertionFlipLocal.set(true); // 還原預設值，避免影響其他呼叫
        }
    }

    // ✅ 新增：跟既有的 fixLogLocal 一樣用 ThreadLocal，避免這個共用 bean
    //    在多執行緒下互相干擾彼此的設定
    private final ThreadLocal<Boolean> applyNameBasedAssertionFlipLocal =
            ThreadLocal.withInitial(() -> true);

    private FixResult fixKarateScriptInternal(String content) {
        // ✅ Bug8：每次呼叫都清空當前 thread 的 fixLog
        fixLogLocal.get().clear();
        try {
            String        cleaned   = step1_GlobalCleanup(content);
            List<Scenario> scenarios = step2_SplitAndProcess(cleaned);
            String        result    = step3_CombineAndOptimize(scenarios, cleaned);
            List<String>  fixes     = new ArrayList<>(fixLogLocal.get());

            // 過濾掉永遠執行的無意義項目（不代表真正做了修正）
            List<String> realFixes = new ArrayList<>();
            for (String f : fixes) {
                if (!f.equals("移除分隔線亂碼") && !f.equals("移除三引號區塊") && !f.equals("清理多餘空行")) {
                    realFixes.add(f);
                }
            }

            if (!realFixes.isEmpty()) {
                System.out.println(String.format("  ┌─ Fixer 自動修正（共 %d 項）", realFixes.size()));
                for (String fix : realFixes) {
                    System.out.println("  │  • " + fix);
                }
                System.out.println("  └─────────────────────────────────────────────────────────────────");
            }

            return new FixResult(result, true, fixes);
        } catch (Exception e) {
            logFix("修正失敗: " + e.getMessage());
            return new FixResult(content, false, new ArrayList<>(fixLogLocal.get()));
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 步驟 1：全局清理
    // ════════════════════════════════════════════════════════════════════════

    private String step1_GlobalCleanup(String content) {
        content = content.replaceAll("(?m)^\\s*---+\\s*.*?---+\\s*$", "");
        logFix("移除分隔線亂碼");

        content = content.replaceAll("\"\"\"[\\s\\S]*?\"\"\"", "");
        logFix("移除三引號區塊");

        // ✅ BugA 修正：只移除真正的 Java 區塊註解標記（/* */），
        //   不碰 Karate 步驟行（* url、* configure 等）
        content = fixCommentFormat(content);

        // ✅ Bug5 修正：cleanExamplesInlineComments 非 | 非空行時立刻重置 inExamples
        content = cleanExamplesInlineComments(content);

        // ✅ Bug6 修正：只清步驟行尾的 inline 說明，不刪整行純 # 開頭
        content = cleanStepInlineComments(content);

        // 修正步驟行中雙單引號參數值（''value'' → 'value'）
        content = fixDoubleQuotedParams(content);

        // v4.3 新增：修正 Examples 表格儲存格帶引號（'US-TX' → US-TX）
        content = fixExamplesQuotedCells(content);

        // v4.2 新增：修正 Scenario Outline 多段 path 中的 <param> 尖括號佔位符
        content = fixOutlinePathAngleBracket(content);

        // v4.2 新增：修正非法 match responseStatus == 語法
        content = fixInvalidMatchSyntax(content);

        // v4.3 新增：把非全集的 match 斷言修正為正向/負向全集
        content = fixPartialStatusMatch(content);

        // ✅ 新增：修正空的 Then match 行（無斷言內容），根據 Scenario 名稱推斷正向/負向
        content = fixEmptyThenMatch(content);

        // ✅ 新增：移除 Examples 只有 header 沒有資料行的 Scenario Outline（會造成 parser 錯誤）
        content = removeEmptyExamplesScenarios(content);

        content = content.replaceAll("\\n{3,}", "\n\n");
        logFix("清理多餘空行");

        // Fix 0a: 拆分同一 Scenario 內有多組 Given→When→Then→Examples 的情況
        content = fixMultipleGivenInScenario(content);

        // Fix 0: 補上缺失的 Scenario Outline: / Scenario: 宣告
        content = fixMissingScenarioOutlineDeclaration(content);

        return content;
    }

    /**
     * 修正 param / request / header / path / url 步驟行中的雙單引號值。
     *
     * 問題根源：LLM 在生成 param 步驟時，把字串值用 JavaScript 語法的單引號包起來，
     * 但 Karate 步驟的賦值右側已經在外層有一層 = '...' 的引號，導致出現 = ''value''。
     * Karate 的 param 值直接送 GraalVM JS eval，''CA-ON'' 會被解析為兩個空字串夾著
     * 識別碼，造成 SyntaxError。
     *
     * 修正規則：
     *   = ''value''   →  = 'value'      （有內容：去掉外層多餘引號）
     *   = ''          →  = ''           （空字串：保留，讓 Karate 代入空值）
     *
     * 適用步驟關鍵字：param / request / header / path / url / set / configure
     * 以及任意 = ''...'' 右值賦值格式（包含 def）。
     */
    private String fixDoubleQuotedParams(String content) {
        StringBuilder sb = new StringBuilder();
        boolean changed = false;

        // 匹配：= ''非空內容''  這種雙層單引號包覆
        // Group 1 = 等號前（含 = 和空白）
        // Group 2 = 引號內的實際值（非空）
        Pattern doubleQuote = Pattern.compile("(=\\s*)''([^']+)''");

        for (String line : content.split("\\R", -1)) {
            String t = line.trim();

            // 只處理步驟行（避免動到 Examples 表格或其他地方）
            boolean isStepLine = t.matches("^(Given|When|Then|And|But|\\*)\\s+.*")
                    || t.matches("^(param|request|header|path|url|set|configure|def)\\s+.*");

            if (isStepLine) {
                Matcher m = doubleQuote.matcher(line);
                if (m.find()) {
                    String fixed = m.replaceAll("$1'$2'");
                    if (!fixed.equals(line)) {
                        logFix("修正雙單引號參數值: " + t.substring(0, Math.min(60, t.length())));
                        line = fixed;
                        changed = true;
                    }
                }
            }

            sb.append(line).append("\n");
        }

        return sb.toString();
    }

    /**
     * v4.4 修正：Scenario Outline 的 path 步驟包含 Examples 欄位名但沒有角括號時，
     * 同樣需要轉換成字串拼接，否則 Karate 在 JS 求值時會 ReferenceError。
     *
     * 覆蓋兩種 LLM 常見輸出格式：
     *
     * 格式 A（含角括號）：
     *   Given path '/api/v3/CountryInfo', <countryCode>
     *   → Given path '/api/v3/CountryInfo/' + countryCode
     *
     * 格式 B（裸變數，無角括號）：
     *   Given path '/api/v3/CountryInfo', countryCode
     *   → Given path '/api/v3/CountryInfo/' + countryCode
     *
     * 只在 Scenario Outline 內、Examples 有對應欄位名時才觸發。
     */
    private String fixOutlinePathAngleBracket(String content) {
        if (!content.contains("Scenario Outline")) return content;

        // 先收集所有 Scenario Outline 的 Examples 欄位名（去角括號）
        Set<String> exampleCols = new HashSet<>();
        for (String line : content.split("\\R", -1)) {
            String t = line.trim();
            if (t.startsWith("|") && t.endsWith("|")) {
                // 判斷是否是 header 行（下一行是數值行則此行是 header）
                // 簡化：把所有 | xxx | 的 xxx 收集起來作為候選欄位名
                for (String cell : t.split("\\|")) {
                    String col = cell.trim();
                    if (!col.isEmpty() && col.matches("[a-zA-Z_][a-zA-Z0-9_]*")) {
                        exampleCols.add(col);
                    }
                }
            }
        }

        String[] lines = content.split("\\R", -1);
        StringBuilder sb = new StringBuilder();
        boolean inOutline = false;
        boolean anyFixed = false;

        for (String line : lines) {
            String t = line.trim();
            if (t.matches("(#\\d+\\s+)?Scenario Outline:.*")) inOutline = true;
            else if ((t.matches("(#\\d+\\s+)?Scenario:.*") && !t.contains("Outline"))
                    || t.startsWith("Feature:") || t.startsWith("Background:")) {
                inOutline = false;
            }

            if (inOutline
                    && t.matches("(?i)^(Given|When|Then|And|But|\\*)\\s+path\\b.*")
                    && t.contains(",")) {

                // 觸發條件 A：含 <param>（原有邏輯）
                // 觸發條件 B：逗號後的 token 是 Examples 欄位名（裸變數）
                boolean hasAngle = t.contains("<");
                boolean hasBareVar = !hasAngle && hasBareExampleVar(t, exampleCols);

                if (hasAngle || hasBareVar) {
                    String fixed = rewritePathSegments(line, exampleCols);
                    if (!fixed.equals(line)) {
                        logFix("修正 path 佔位符 → 字串拼接: "
                                + t.substring(0, Math.min(70, t.length())));
                        line = fixed;
                        anyFixed = true;
                    }
                }
            }
            sb.append(line).append("\n");
        }
        return sb.toString();
    }

    /** 判斷 path 步驟的逗號後是否有裸的 Examples 欄位名 */
    private boolean hasBareExampleVar(String trimmedLine, Set<String> exampleCols) {
        int commaIdx = trimmedLine.indexOf(',');
        if (commaIdx < 0) return false;
        String afterComma = trimmedLine.substring(commaIdx + 1);
        for (String token : afterComma.split(",")) {
            String tok = token.trim();
            if (exampleCols.contains(tok)) return true;
        }
        return false;
    }

    /**
     * 把單行的 path 多段語法轉換成字串拼接。向下相容舊呼叫（無 exampleCols）。
     */
    private String rewritePathSegments(String line) {
        return rewritePathSegments(line, Collections.emptySet());
    }

    /**
     * 把單行的 path 多段語法轉換成字串拼接。
     *
     * 輸入（角括號格式）：  Given path '/api/v3/CountryInfo', <countryCode>
     * 輸入（裸變數格式）：  Given path '/api/v3/CountryInfo', countryCode
     * 輸出：               Given path '/api/v3/CountryInfo/' + countryCode
     *
     * 輸入：  * path '/api/v3/PublicHolidays', <year>, <countryCode>
     * 輸出：  * path '/api/v3/PublicHolidays/' + year + '/' + countryCode
     */
    private String rewritePathSegments(String line, Set<String> exampleCols) {
        // 找到 path 關鍵字之後的全部內容
        java.util.regex.Matcher pathM = java.util.regex.Pattern
                .compile("^(\\s*(?:Given|When|Then|And|But|\\*)\\s+path\\s+)(.+)$")
                .matcher(line);
        if (!pathM.find()) return line;

        String prefix   = pathM.group(1);                          // 例："    Given path "
        String rest     = pathM.group(2).replaceAll("\\s*#.*$", "").trim(); // 去行尾註解

        // 用逗號切分段落
        String[] segs = rest.split(",");
        if (segs.length < 2) return line; // 只有一段，不處理

        // 判斷是否含有 <param>
        boolean hasAngle = false;
        for (String s : segs) if (s.trim().contains("<")) { hasAngle = true; break; }
        if (!hasAngle) return line;

        StringBuilder result = new StringBuilder();
        for (int i = 0; i < segs.length; i++) {
            String seg = segs[i].trim();

            // <param> → 裸變數名
            java.util.regex.Matcher anglM = java.util.regex.Pattern
                    .compile("^<([^>]+)>$").matcher(seg);
            // 'quoted' or "quoted"
            java.util.regex.Matcher quotM = java.util.regex.Pattern
                    .compile("^['\"]([^'\"]*)['\"]$").matcher(seg);

            if (anglM.matches()) {
                // 角括號格式 <param>
                String varName = anglM.group(1).trim();
                if (result.length() == 0) {
                    result.append(varName);
                } else {
                    appendSlashBefore(result);
                    result.append(varName);
                }
            } else if (!exampleCols.isEmpty() && exampleCols.contains(seg)
                    && seg.matches("[a-zA-Z_][a-zA-Z0-9_]*")) {
                // 裸變數格式：token 是 Examples 欄位名（無角括號）
                if (result.length() == 0) {
                    result.append(seg);
                } else {
                    appendSlashBefore(result);
                    result.append(seg);
                }
            } else if (quotM.matches()) {
                String val = quotM.group(1);
                if (val.isEmpty()) continue;  // 空段跳過
                if (result.length() == 0) {
                    // 確保 quoted 首段以 / 結尾
                    if (!val.endsWith("/")) val = val + "/";
                    result.append("'").append(val).append("'");
                } else {
                    // 後續 quoted 段：加 + '/segment' 或直接連接
                    appendSlashBefore(result);
                    result.append("'").append(val).append("'");
                }
            } else {
                // 其他（裸數字、已有拼接等），直接拼
                if (result.length() > 0) appendSlashBefore(result);
                result.append(seg);
            }
        }

        // 如果沒有任何 <param>，不修改
        if (rest.equals(result.toString())) return line;

        // 用 + 連接各段
        String joined = result.toString().replace("\0SEP\0", " + ");
        return prefix + joined;
    }

    /**
     * 在 StringBuilder 末尾已有的字串中確保路徑分隔符 /，然後追加 " + "。
     * 邏輯：若末尾已是 '/' 或 /'，直接加 " + "；否則在末尾插入 /'
     */
    private void appendSlashBefore(StringBuilder sb) {
        String s = sb.toString();
        // 末尾是引號字串且不以 / 結尾
        if (s.endsWith("'") && !s.endsWith("/'")) {
            sb.setLength(sb.length() - 1);  // 去掉結尾的 '
            sb.append("/'");               // 補上 /'
        } else if (s.endsWith("\"") && !s.endsWith("/\"")) {
            sb.setLength(sb.length() - 1);
            sb.append("/\"");
        }
        sb.append(" + ");
    }

    /**
     *
     * Karate 沒有此語法，但 LLM 在處理 Scenario Outline <expectedStatus> 時常常產出。
     * 修正規則：
     *   Then match responseStatus == <X>   → Then match <X> contains responseStatus
     *   Then match responseStatus == 200   → Then status 200
     */
    private String fixInvalidMatchSyntax(String content) {
        boolean changed = false;

        // 修正動態變數版本：== <var>
        String fixed = content.replaceAll(
                "(?m)([ \\t]*Then[ \\t]+)match[ \\t]+responseStatus[ \\t]*==[ \\t]*(<[^>]+>)",
                "$1match $2 contains responseStatus"
        );
        if (!fixed.equals(content)) { changed = true; content = fixed; }

        // 修正固定數字版本：== 200
        fixed = content.replaceAll(
                "(?m)([ \\t]*Then[ \\t]+)match[ \\t]+responseStatus[ \\t]*==[ \\t]*(\\d+)",
                "$1status $2"
        );
        if (!fixed.equals(content)) { changed = true; content = fixed; }

        if (changed) logFix("修正非法 match responseStatus == 語法");
        return content;
    }

    /**
     * v4.3 新增：修正 Examples 表格儲存格帶引號。
     *
     * 問題根源（真實錯誤）：
     *   Examples 表格：| 'US-TX' | 12 |
     *   步驟行：And param countyCode = '<countyCode>'
     *   代入後：And param countyCode = ''US-TX''
     *   → JS SyntaxError: Expected ; but found US
     *
     * 修正：把 Examples 表格儲存格內的單引號包覆值去掉引號。
     *   | 'US-TX' | → | US-TX |
     *   | 'DE-BW' | → | DE-BW |
     */
    private String fixExamplesQuotedCells(String content) {
        String[] lines = content.split("\\R", -1);
        StringBuilder sb = new StringBuilder();
        boolean inExamples = false;
        boolean changed = false;

        for (String line : lines) {
            String t = line.trim();
            if (t.startsWith("Examples:")) inExamples = true;
            else if (t.startsWith("Scenario") || t.startsWith("Feature:") || t.startsWith("Background:")) inExamples = false;

            if (inExamples && t.startsWith("|") && t.contains("'")) {
                // 只修正儲存格內的 'value' → value（不動步驟行的引號）
                String fixed = line.replaceAll("\\|\\s*'([^'|]+)'\\s*(?=\\|)", "| $1 ");
                if (!fixed.equals(line)) {
                    logFix("修正 Examples 儲存格引號: " + t.substring(0, Math.min(60, t.length())));
                    line = fixed;
                    changed = true;
                }
            }
            sb.append(line).append("\n");
        }
        return sb.toString();
    }

    /**
     * v4.3 新增：把非全集的 match 斷言修正為正向或負向全集。
     * v4.4 更新：同時處理 Then status N 單一 code 寫法。
     *
     * 全集定義：
     *   正向：match [200, 201, 202, 204] contains responseStatus
     *   負向：match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus
     *
     * 修正規則：
     *   Then status 200/201/202/204          → 正向全集
     *   Then status 400/401/403/404/422/...  → 負向全集
     *   match 只含 2xx                        → 正向全集
     *   match 含 4xx/5xx 或混合               → 負向全集
     *   已是完整全集                           → 不動
     */
    private String fixPartialStatusMatch(String content) {
        // ✅ 修正：上一版只擋了 Step 3（名稱語義翻轉），但 Step 1、Step 2 一樣會
        //    無條件把「不是純 2xx」的斷言預設當成負向全集，同樣會蓋掉 Stage 2
        //    根據真實 HTTP 探測證據寫好的斷言（例如某個 Scenario Outline 裡
        //    不同 Examples 列真實回應有 200 也有其他狀態碼，LLM 寫出混合清單
        //    去對應，Step 2 卻會把它強制收斂成純負向全集）。
        //    這裡改成整個函式（Step 1~3）在 Stage 2 模式下直接跳過，完整信任
        //    呼叫端已經根據真實證據決定好的斷言，不做任何啟發式改寫。
        if (!applyNameBasedAssertionFlipLocal.get()) {
            return content;
        }

        final String POSITIVE_FULL = "Then match [200, 201, 202, 204] contains responseStatus";
        final String NEGATIVE_FULL = "Then match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus";

        // Step 1: 把 Then status N 轉換為全集
        java.util.regex.Pattern statusPat = java.util.regex.Pattern.compile(
                "(?m)([ \\t]*)(Then|And)[ \\t]+status[ \\t]+(\\d+)");
        java.util.regex.Matcher sm = statusPat.matcher(content);
        StringBuffer sb1 = new StringBuffer();
        while (sm.find()) {
            String indent = sm.group(1);
            int code = Integer.parseInt(sm.group(3));
            String replacement;
            if (code >= 200 && code < 300) {
                replacement = indent + POSITIVE_FULL;
                logFix("修正 Then status " + code + " → 正向全集");
            } else if (code >= 400) {
                replacement = indent + NEGATIVE_FULL;
                logFix("修正 Then status " + code + " → 負向全集");
            } else {
                replacement = sm.group(0); // 其他 code（1xx/3xx）不動
            }
            sm.appendReplacement(sb1, java.util.regex.Matcher.quoteReplacement(replacement));
        }
        sm.appendTail(sb1);
        content = sb1.toString();

        // Step 2: 把非全集的 match [...] contains responseStatus 轉換為全集
        java.util.regex.Pattern matchPat = java.util.regex.Pattern.compile(
                "(?m)([ \\t]*)(Then|And|\\*)[ \\t]+match[ \\t]+(\\[[^\\]]+\\])[ \\t]+contains[ \\t]+responseStatus");
        java.util.regex.Matcher m = matchPat.matcher(content);
        StringBuffer sb2 = new StringBuffer();
        while (m.find()) {
            String indent = m.group(1);
            String codeList = m.group(3);

            // 已是正向全集或負向全集 → 不動（由 Step 3 根據名稱語義決定是否翻轉）
            if (codeList.equals("[200, 201, 202, 204]") ||
                    codeList.equals("[400, 401, 403, 404, 405, 409, 422, 429]")) {
                m.appendReplacement(sb2, java.util.regex.Matcher.quoteReplacement(m.group(0)));
                continue;
            }

            boolean has2xx    = codeList.matches(".*\\b(200|201|202|204)\\b.*");
            boolean has4xx5xx = codeList.matches(".*\\b(400|401|402|403|404|422|429|500|503)\\b.*");

            String replacement;
            if (has2xx && !has4xx5xx) {
                replacement = indent + POSITIVE_FULL;
                logFix("修正不完整正向斷言 " + codeList + " → 正向全集");
            } else {
                replacement = indent + NEGATIVE_FULL;
                logFix("修正不完整/混合斷言 " + codeList + " → 負向全集");
            }
            m.appendReplacement(sb2, java.util.regex.Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb2);
        content = sb2.toString();

        // Step 3: 名稱語義校驗 — 根據 Scenario 名稱翻轉斷言方向（保留名稱不動）
        // 把整個 feature 按 #NNN 區塊切割，對每個 Scenario 區塊獨立判斷
        String[] blocks = content.split("(?=(?m)^[ \\t]*#\\d+)");
        StringBuilder sb3 = new StringBuilder();
        for (String block : blocks) {
            sb3.append(fixBlockAssertionByName(block, POSITIVE_FULL, NEGATIVE_FULL));
        }
        return sb3.toString();
    }

    /**
     * ✅ 新增：修正空的 Then match 行（無任何斷言內容）。
     *
     * 問題：LLM 偶爾生成 "Then match" 但後面沒有任何內容，
     * 導致 Karate parser 報 "extraneous input '\r\n    Given'"。
     *
     * 修正策略：
     *   - 根據同一 Scenario 名稱推斷正向/負向（與 fixPartialStatusMatch Step 3 同邏輯）
     *   - 正向 → Then match [200, 201, 202, 204] contains responseStatus
     *   - 負向 → Then match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus
     *   - 無法判斷 → 預設負向全集（保守策略，避免 parser 崩潰）
     */
    /**
     * ✅ 新增：移除 Examples 只有 header 沒有資料行的 Scenario Outline。
     *
     * 問題：LLM 偶爾生成如下結構，Examples 只有欄位名稱沒有實際測試資料：
     *   Scenario Outline: Negative 4xx - ...
     *     Given path '...'
     *     When method get
     *     Then match [...] contains responseStatus
     *     Examples:
     *       | countryCode |
     *   ← 沒有資料行，直接接下一個 Scenario 或注解
     *
     * 這種空 Examples 的 Scenario Outline 會造成 Karate parser 報錯或產生 0 個測試。
     * 修正：整個 Scenario 區塊刪除。
     */
    private String removeEmptyExamplesScenarios(String content) {
        if (content == null || content.isEmpty()) return content;

        String[] lines = content.split("\n", -1);
        List<String> result   = new ArrayList<>();
        List<String> buf      = new ArrayList<>();
        boolean inScenario    = false;
        boolean hasExamples   = false;
        boolean hasDataRow    = false; // Examples 下有至少一行 | data | 的資料行
        boolean headerSeen    = false; // 已經看過 Examples 的 header 行了
        int     removed       = 0;

        for (int i = 0; i < lines.length; i++) {
            String line    = lines[i];
            String trimmed = line.trim();

            // Feature / Background → 直接輸出
            if (trimmed.startsWith("Feature:") || trimmed.startsWith("Background:")) {
                if (inScenario) {
                    flushScenarioBuf2(result, buf, hasExamples, hasDataRow);
                    if (hasExamples && !hasDataRow) removed++;
                }
                inScenario = false; hasExamples = false; hasDataRow = false; headerSeen = false;
                buf.clear();
                result.add(line);
                continue;
            }

            // 新 Scenario 開始 → flush 前一個
            if (trimmed.startsWith("Scenario Outline:") || trimmed.startsWith("Scenario:")) {
                if (inScenario) {
                    boolean skip = hasExamples && !hasDataRow;
                    flushScenarioBuf2(result, buf, hasExamples, hasDataRow);
                    if (skip) removed++;
                }
                inScenario = true; hasExamples = false; hasDataRow = false; headerSeen = false;
                buf.clear();
                buf.add(line);
                continue;
            }

            // #NNN 標籤行：如果前一個 Scenario 是空 Examples，flush 並記錄
            if (trimmed.matches("#\\d+.*")) {
                if (inScenario) {
                    boolean skip = hasExamples && !hasDataRow;
                    flushScenarioBuf2(result, buf, hasExamples, hasDataRow);
                    if (skip) removed++;
                    inScenario = false; hasExamples = false; hasDataRow = false; headerSeen = false;
                    buf.clear();
                }
                result.add(line);
                continue;
            }

            if (!inScenario) {
                result.add(line);
                continue;
            }

            // 在 Scenario 內
            if (trimmed.startsWith("Examples:") || trimmed.equals("Examples:")) {
                hasExamples = true;
                headerSeen  = false;
                buf.add(line);
                continue;
            }

            if (hasExamples && trimmed.startsWith("|")) {
                if (!headerSeen) {
                    headerSeen = true; // 第一個 | 行是 header
                } else {
                    hasDataRow = true; // 第二個以後是資料行
                }
                buf.add(line);
                continue;
            }

            // 非 | 非空行，且在 Examples 後 → 離開 Examples 狀態
            if (hasExamples && !trimmed.isEmpty() && !trimmed.startsWith("|")) {
                // 遇到下一個 Given/When/Then 等，代表 Examples 結束了
                // 不重置 hasExamples，讓後面的 flush 判斷
            }

            buf.add(line);
        }

        // flush 最後一個
        if (inScenario) {
            boolean skip = hasExamples && !hasDataRow;
            flushScenarioBuf2(result, buf, hasExamples, hasDataRow);
            if (skip) removed++;
        }

        if (removed > 0) logFix("移除空 Examples（無資料行）的 Scenario Outline " + removed + " 個");
        return String.join("\n", result);
    }

    private void flushScenarioBuf2(List<String> result, List<String> buf,
                                   boolean hasExamples, boolean hasDataRow) {
        if (buf.isEmpty()) return;
        if (hasExamples && !hasDataRow) {
            // 空 Examples → 整個 Scenario 丟棄
            return;
        }
        result.addAll(buf);
    }

    private String fixEmptyThenMatch(String content) {
        final String POSITIVE_FULL = "Then match [200, 201, 202, 204] contains responseStatus";
        final String NEGATIVE_FULL = "Then match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus";

        // 切割成 #NNN 區塊逐一處理
        String[] blocks = content.split("(?=(?m)^[ \\t]*#\\d+)");
        StringBuilder result = new StringBuilder();
        boolean changed = false;

        for (String block : blocks) {
            // 先找 Scenario 名稱以判斷方向
            java.util.regex.Matcher nameMatcher = java.util.regex.Pattern
                    .compile("(?m)^[ \\t]*Scenario(?:\\s+Outline)?:\\s*(.+)$")
                    .matcher(block);
            String lowerName = nameMatcher.find() ? nameMatcher.group(1).trim().toLowerCase() : "";

            boolean isNegative = lowerName.contains("invalid")
                    || lowerName.contains("negative")
                    || lowerName.contains("error")
                    || lowerName.contains("missing")
                    || lowerName.contains("out of range")
                    || lowerName.contains("below")
                    || lowerName.contains("above")
                    || lowerName.contains("exceed")
                    || lowerName.contains("wrong")
                    || lowerName.contains("bad");

            String replacement = isNegative ? NEGATIVE_FULL : POSITIVE_FULL;

            // 找「Then match」後面只有空白（或什麼都沒有）的行，補全斷言
            String fixed = block.replaceAll(
                    "(?m)^([ \\t]*)(Then match|match)[ \\t]*$",
                    "$1" + replacement
            );

            if (!fixed.equals(block)) {
                changed = true;
            }
            result.append(fixed);
        }

        if (changed) logFix("補全空的 Then match 行（根據 Scenario 名稱推斷斷言方向）");
        return result.toString();
    }

    /**
     * Step 3 helper：根據 Scenario 名稱的語義判斷斷言方向是否正確，不符則翻轉。
     * Scenario 名稱行完全不動，只改 Then match [...] 那一行。
     */
    private String fixBlockAssertionByName(String block, String positiveFull, String negativeFull) {
        java.util.regex.Matcher nameMatcher = java.util.regex.Pattern
                .compile("(?m)^[ \\t]*Scenario(?:\\s+Outline)?:\\s*(.+)$")
                .matcher(block);
        if (!nameMatcher.find()) return block;

        String lowerName = nameMatcher.group(1).trim().toLowerCase();

        // 負向語義關鍵字（API 無關的通用詞）
        boolean nameIsNegative = lowerName.contains("invalid")
                || lowerName.contains("negative")
                || lowerName.contains("error")
                || lowerName.contains("fail")
                || lowerName.contains("below minimum")
                || lowerName.contains("above maximum")
                || lowerName.contains("not conforming");

        // 正向語義關鍵字（且不含負向關鍵字才算純正向）
        boolean nameIsPositive = !nameIsNegative && (
                lowerName.contains("valid")
                        || lowerName.contains("positive")
                        || lowerName.contains("success"));

        if (!nameIsNegative && !nameIsPositive) return block; // 名稱無語義信號，不修改

        boolean hasPositive = block.contains(positiveFull);
        boolean hasNegative = block.contains(negativeFull);

        if (nameIsNegative && hasPositive && !hasNegative) {
            logFix("名稱含負向語義（" + nameMatcher.group(1).trim() + "）→ 斷言翻轉為負向全集");
            return block.replace(positiveFull, negativeFull);
        }
        if (nameIsPositive && hasNegative && !hasPositive) {
            logFix("名稱含正向語義（" + nameMatcher.group(1).trim() + "）→ 斷言翻轉為正向全集");
            return block.replace(negativeFull, positiveFull);
        }
        return block;
    }

    /**
     *
     * ✅ BugA 修正（核心）：
     *   原版用 t.startsWith("* ") 來識別 Java 區塊註解的內容行，
     *   但這同時刪掉了 Karate 的 "* url 'https://...'" 等步驟行。
     *   修正後只刪「以 /* 開頭」或「等於 *」的行，
     *   Karate 的 * 步驟行完全不動。
     */
    private String fixCommentFormat(String content) {
        StringBuilder sb = new StringBuilder();
        for (String line : content.split("\\R", -1)) {
            String t = line.trim();

            // 只刪真正的 Java 區塊註解標記行
            // ✅ BugA：移除 t.startsWith("* ") 的誤判條件
            if (t.startsWith("/*") || t.equals("*/")) {
                logFix("移除區塊註解標記行");
                continue;
            }

            // // → #（但保留 URL 中的 //）
            if (line.contains("//") && !line.matches(".*https?://.*")) {
                int pos = findDoubleSlash(line);
                if (pos != -1) {
                    line = line.substring(0, pos) + "#" + line.substring(pos + 2);
                    logFix("轉換 // 為 #");
                }
            }

            sb.append(line).append("\n");
        }
        return sb.toString();
    }

    /** 找到不在字串內的 // 位置 */
    private int findDoubleSlash(String line) {
        boolean inSingle = false, inDouble = false;
        for (int i = 0; i < line.length() - 1; i++) {
            char c = line.charAt(i);
            if (c == '\'' && !inDouble) inSingle = !inSingle;
            else if (c == '"'  && !inSingle) inDouble = !inDouble;
            if (!inSingle && !inDouble && c == '/' && line.charAt(i + 1) == '/') return i;
        }
        return -1;
    }

    /**
     * 清理 Examples 表格行（| ... |）末尾的行尾 inline 註解。
     * ✅ Bug5 修正：遇到非 | 開頭的非空行立刻重置 inExamples。
     */
    private String cleanExamplesInlineComments(String content) {
        StringBuilder sb        = new StringBuilder();
        boolean       inExamples = false;
        boolean       changed   = false;

        for (String line : content.split("\\R", -1)) {
            String t = line.trim();

            if (t.startsWith("Examples:")) {
                inExamples = true;
                sb.append(line).append("\n");
                continue;
            }

            // ✅ Bug5：非 | 非空行的處理
            if (inExamples && !t.isEmpty() && !t.startsWith("|")) {
                // ✅ 修正：純 # 注解行（如 # invalid year values）不離開 Examples 狀態，直接跳過
                if (t.startsWith("#")) {
                    changed = true;
                    continue; // 刪除這行，保持 inExamples = true
                }
                inExamples = false; // 其他非 | 行（如 Given/When）才真正離開
            }

            if (inExamples && t.startsWith("|")) {
                // ── 策略一：先清 cell 內純 # 注解欄位（如 | # typical | ） ──────
                // 把 | # ... | 這種 cell 完整刪除，避免欄位數不符 header
                String cleaned = line;
                // 切開每個 cell，過濾掉內容是 # 開頭的 cell
                // 格式：| cell1 | cell2 | # comment | cell3 |
                if (cleaned.contains("#")) {
                    // 用 regex 把 | 之間是純 # 注解的 cell 刪掉
                    // 匹配 | 空白 # 任意文字 空白 |（前後保留一個 |）
                    String before = cleaned;
                    cleaned = cleaned.replaceAll("\\|\\s*#[^|]*(?=\\|)", "");
                    if (!cleaned.equals(before)) {
                        changed = true;
                    }
                }

                // ── 策略二：清最後一個 | 之後殘留的行尾 # 注解 ──────────────────
                // 如 | US | DE | # trailing comment
                if (cleaned.contains("#")) {
                    int lastPipe = cleaned.lastIndexOf("|");
                    int hashPos  = cleaned.indexOf("#", lastPipe);
                    if (hashPos > lastPipe) {
                        cleaned = cleaned.substring(0, hashPos).stripTrailing();
                        changed = true;
                    }
                }

                line = cleaned;
            }

            sb.append(line).append("\n");
        }

        if (changed) logFix("清理 Examples 表格行尾及 cell 內 inline 註解");
        return sb.toString();
    }

    /**
     * 清理 Scenario 步驟行後面的行尾 inline 說明（Given ... # remark）。
     *
     * ✅ Bug6 修正：
     *   - 【不刪】任何整行純 # 開頭的行（#NNN 標籤、純說明行全部保留）
     *   - 【只清】步驟行（Given/When/Then/And/But/*）後面附帶的行尾 # 說明
     */
    private String cleanStepInlineComments(String content) {
        StringBuilder sb        = new StringBuilder();
        boolean       inScenario = false;
        boolean       inExamples = false;
        boolean       changed   = false;

        Pattern stepPat = Pattern.compile(
                "^(Given|When|Then|And|But|\\*)\\s+.*"
        );

        for (String line : content.split("\\R", -1)) {
            String t = line.trim();

            if (t.startsWith("Feature:") || t.startsWith("Background:")) {
                inScenario = false; inExamples = false;
                sb.append(line).append("\n");
                continue;
            }
            if (isScenarioDeclaration(t)) {
                inScenario = true; inExamples = false;
                sb.append(line).append("\n");
                continue;
            }
            if (t.startsWith("Examples:")) {
                inExamples = true;
                sb.append(line).append("\n");
                continue;
            }
            // ✅ Bug5：重置 Examples 狀態
            if (inExamples && !t.isEmpty() && !t.startsWith("|")) {
                inExamples = false;
            }

            // 步驟行後的行尾 inline 說明 → 截斷
            if (inScenario && !inExamples &&
                    stepPat.matcher(t).matches() &&
                    line.contains("#") &&
                    !line.matches(".*https?://.*")) {
                int pos = findHashOutsideQuotes(line);
                if (pos != -1) {
                    line = line.substring(0, pos).stripTrailing();
                    logFix("清理步驟行尾 inline 說明");
                    changed = true;
                }
            }
            // ✅ Bug6：純 # 整行（含 #NNN 標籤）完全保留，不進入上面的 if

            sb.append(line).append("\n");
        }

        return sb.toString();
    }

    /** 找到不在引號內的 # 位置（用於行尾 inline 說明偵測） */
    private int findHashOutsideQuotes(String line) {
        boolean inSingle = false, inDouble = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\'' && !inDouble) inSingle = !inSingle;
            else if (c == '"'  && !inSingle) inDouble = !inDouble;
            else if (c == '#'  && !inSingle && !inDouble) return i;
        }
        return -1;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 步驟 2：切割並單獨處理每個 Scenario
    // ════════════════════════════════════════════════════════════════════════

    private static class Scenario {
        String       name;
        List<String> lines;
        boolean      isValid;
        boolean      isOutline;

        Scenario(String name, List<String> lines, boolean isOutline) {
            this.name      = name;
            this.lines     = lines;
            this.isOutline = isOutline;
            this.isValid   = true;
        }
    }

    private List<Scenario> step2_SplitAndProcess(String content) {
        List<Scenario> result = new ArrayList<>();
        for (String block : splitScenarioBlocks(content)) {
            Scenario s = processOneScenario(block);
            if (s.isValid) {
                result.add(s);
            } else {
                logFix("移除不完整的 Scenario: " + s.name);
            }
        }
        return result;
    }

    /**
     * 切割 Scenario 區塊。
     *
     * ✅ Bug1 修正：使用 isScenarioDeclaration() 識別切割起點。
     *
     * ✅ BugB 修正（核心）：
     *   原版任何非 # 行（包含空行）都會 pendingComments.clear()，
     *   導致 Scenario 前的 # 標籤行因為後面有空行而消失。
     *
     *   修正策略：
     *   ① 用 hasSeenFirstScenario 旗標區分兩個區域：
     *      · Background 區域（第一個 Scenario 之前）：
     *        不使用 pendingComments，交給 extractBackground 處理
     *      · Scenario 之間：
     *        # 行 → 加入 pendingComments
     *        空行 → 不清除 pendingComments（讓標籤行能跨越空行）
     *        其他非 # 非空行 → 清除 pendingComments（避免跨段污染）
     *   ② 找到下一個 Scenario 宣告時，把 pendingComments 貼到區塊開頭
     */
    private List<String> splitScenarioBlocks(String content) {
        List<String>  blocks              = new ArrayList<>();
        List<String>  pendingComments     = new ArrayList<>();
        StringBuilder current             = new StringBuilder();
        boolean       inScenario          = false;
        boolean       inExamples          = false;
        boolean       hasSeenFirstScenario = false; // ✅ BugB：旗標

        for (String line : content.split("\\R", -1)) {
            String t = line.trim();

            // 追蹤 Examples 狀態
            if (t.startsWith("Examples:")) {
                inExamples = true;
            } else if (inExamples && !t.isEmpty() && !t.startsWith("|")) {
                inExamples = false;
            }

            // Scenario 宣告行 → 切割點
            if (isScenarioDeclaration(t) && !inExamples) {
                if (inScenario && current.length() > 0) {
                    blocks.add(current.toString());
                }
                current = new StringBuilder();

                // ✅ BugB：把 Scenario 之間暫存的純 # 標籤行貼到新區塊開頭
                for (String pending : pendingComments) {
                    current.append(pending).append("\n");
                }
                pendingComments.clear();

                inScenario           = true;
                hasSeenFirstScenario = true;
                current.append(line).append("\n");
                continue;
            }

            if (inScenario) {
                current.append(line).append("\n");
            } else {
                // ✅ BugB：Background 區域不使用 pendingComments
                if (hasSeenFirstScenario) {
                    // Scenario 之間的區域
                    if (t.startsWith("#")) {
                        // 純 # 標籤行 → 暫存
                        pendingComments.add(line);
                    } else if (!t.isEmpty()) {
                        // 非空的實質內容行（不是空行）→ 清除暫存，避免跨段污染
                        // ✅ BugB：空行（t.isEmpty()）不執行 clear，標籤行可跨越空行
                        pendingComments.clear();
                    }
                    // 空行 → 不做任何事，保留 pendingComments
                }
                // Background 區域（hasSeenFirstScenario = false）：完全不動 pendingComments
            }
        }

        if (current.length() > 0) blocks.add(current.toString());
        return blocks;
    }

    /** 處理單一 Scenario 區塊 */
    private Scenario processOneScenario(String block) {
        List<String> lines     = new ArrayList<>(Arrays.asList(block.split("\\R", -1)));
        String       name      = extractScenarioName(block);
        boolean      isOutline = block.contains("Scenario Outline");

        Set<String>  headers      = extractExampleHeaders(lines);
        Set<String>  declaredVars = new LinkedHashSet<>();
        List<String> processed    = new ArrayList<>();

        for (String line : lines) {
            String t = line.trim();
            if (t.isEmpty()) continue;

            // ✅ Bug7：使用 isDefStatement() 涵蓋 def / * def / Given def 所有格式
            if (isDefStatement(t)) {
                line = fixDefStatement(line, headers, declaredVars);
                if (line == null) continue;
            } else if (t.startsWith("|")) {
                line = fixTableLine(line, headers);
                if (line == null) continue;
            } else if (t.matches("(Given|When|Then|And|But|\\*)\\s+.*")) {
                line = injectMissingAngleBrackets(line, headers, declaredVars);
            }

            processed.add(line);
        }

        Scenario s = new Scenario(name, processed, isOutline);
        s.isValid = checkScenarioComplete(processed, isOutline);
        return s;
    }

    private String extractScenarioName(String block) {
        Matcher m = Pattern.compile("Scenario(?:\\s+Outline)?:\\s*(.+)").matcher(block);
        return m.find() ? m.group(1).trim() : "Unknown";
    }

    private Set<String> extractExampleHeaders(List<String> lines) {
        Set<String> headers    = new LinkedHashSet<>();
        boolean     inExamples = false;
        for (String line : lines) {
            String t = line.trim();
            if (t.startsWith("Examples:")) { inExamples = true; continue; }
            if (inExamples && t.startsWith("|")) {
                for (String cell : t.split("\\|")) {
                    String h = cell.trim().replaceAll("[<>]", "");
                    if (!h.isEmpty()) headers.add(h);
                }
                break;
            }
            if (inExamples && !t.isEmpty() && !t.startsWith("|")) inExamples = false;
        }
        return headers;
    }

    /**
     * ✅ Bug4 修正：只在 rhs 真正為空時才動作；rhs 有值時完全保留原樣。
     * ✅ Bug7 修正：regex 補上 \\*\\s+ 前綴，正確解析 * def varName = ... 格式。
     */
    private String fixDefStatement(String line, Set<String> headers, Set<String> declaredVars) {
        Matcher m = Pattern.compile("((\\*\\s+|Given\\s+)?def\\s+)(\\w+)\\s*=?\\s*(.*)").matcher(line.trim());
        if (!m.find()) return line;

        String prefix  = m.group(1);
        String varName = m.group(3);
        String rhs     = m.group(4).trim().replaceAll("^=\\s*", "");

        declaredVars.add(varName);

        if (rhs.isEmpty()) {
            if (headers.contains(varName)) {
                logFix("補充空 def: " + varName);
                return "    " + prefix + varName + " = '<" + varName + ">'";
            } else {
                logFix("刪除空 def（無對應 header）: " + varName);
                return null;
            }
        }

        // ✅ Bug4：rhs 有值 → 完全保留原樣
        return line;
    }

    private String fixTableLine(String line, Set<String> headers) {
        line = line.replaceAll("[<>]", "");
        List<String> cells = new ArrayList<>();
        for (String cell : line.split("\\|")) {
            String c = cell.trim();
            if (!c.isEmpty()) cells.add(c);
        }
        if (cells.isEmpty()) { logFix("刪除空表格行"); return null; }
        if (!headers.isEmpty() && cells.size() > headers.size()) {
            cells = cells.subList(0, headers.size());
            logFix("修剪多餘表格欄位");
        }
        // v4.2 新增：列數不足時從左側補空格子
        // 最常見情況：空白的第一欄（如空 breed 值）被 LLM 完全省略
        if (!headers.isEmpty() && cells.size() < headers.size()) {
            int missing = headers.size() - cells.size();
            for (int i = 0; i < missing; i++) {
                cells.add(0, "");
            }
            logFix("補充缺少的表格欄位（" + missing + " 個）");
        }
        return "      | " + String.join(" | ", cells) + " |";
    }

    private String injectMissingAngleBrackets(String line, Set<String> headers, Set<String> declaredVars) {
        for (String header : headers) {
            if (declaredVars.contains(header)) continue;
            Pattern p = Pattern.compile("=\\s*" + Pattern.quote(header) + "(?![>\\w])");
            if (p.matcher(line).find()) {
                line = p.matcher(line).replaceAll("= '<" + header + ">'");
                logFix("補充缺少的 <> 參數: " + header);
            }
        }
        return line;
    }

    private boolean checkScenarioComplete(List<String> lines, boolean isOutline) {
        boolean hasScenarioLine = false, hasSteps = false, hasExamples = false;
        for (String line : lines) {
            String t = line.trim();
            if (isScenarioDeclaration(t))                          hasScenarioLine = true;
            if (t.matches("(Given|When|Then|And|But|\\*)\\s+.*")) hasSteps        = true;
            if (t.startsWith("Examples:"))                         hasExamples     = true;
        }
        if (!hasScenarioLine || !hasSteps) return false;
        if (isOutline && !hasExamples)     return false;
        return true;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 步驟 3：組合並最終優化
    // ════════════════════════════════════════════════════════════════════════

    private String step3_CombineAndOptimize(List<Scenario> scenarios, String cleaned) {
        StringBuilder sb = new StringBuilder();

        String feature = extractFeatureLine(cleaned);
        if (!feature.isEmpty()) sb.append(feature).append("\n\n");

        // ✅ BugA/BugB：Background 從 cleaned 直接提取，
        //   不依賴 splitScenarioBlocks 的狀態，確保 * url 等設定行不遺漏
        String bg = extractBackground(cleaned);
        if (!bg.isEmpty()) sb.append(bg).append("\n\n");

        for (Scenario s : scenarios) {
            for (String line : s.lines) sb.append(line).append("\n");
            sb.append("\n");
        }

        String combined = sb.toString();
        combined = removeUnusedVariables(combined);
        combined = removeDuplicateSteps(combined);
        combined = standardizeIndentation(combined);
        combined = combined.replaceAll("\\n{3,}", "\n\n").trim();

        return combined;
    }

    private String extractFeatureLine(String content) {
        Matcher m = Pattern.compile("(?m)^\\s*Feature:.*$").matcher(content);
        return m.find() ? m.group().trim() : "";
    }

    /**
     * 提取 Background 區塊（含 * url、設定行、# 說明行等所有內容）。
     * 從 Background: 開始，直到第一個 Scenario 宣告之前為止。
     *
     * ✅ BugA/B：直接掃描 cleaned 全文，不依賴 splitScenarioBlocks 的狀態，
     *            所以 * url 行不會因為其他地方的狀態問題而遺漏。
     */
    private String extractBackground(String content) {
        StringBuilder bg = new StringBuilder();
        boolean       in = false;

        for (String line : content.split("\\R", -1)) {
            String t = line.trim();

            if (t.startsWith("Background:")) {
                in = true;
            } else if (isScenarioDeclaration(t)) {
                break; // 第一個 Scenario 宣告 → 停止
            }

            if (in) bg.append(line).append("\n");
        }

        return bg.toString().trim();
    }

    /**
     * ✅ Bug3 修正：使用 word boundary (\\b) 精確比對，
     *   避免變數名是另一個詞的子字串時誤判使用次數。
     */
    private String removeUnusedVariables(String content) {
        List<String>         lines        = new ArrayList<>(Arrays.asList(content.split("\\R", -1)));
        Map<String, Integer> defLineIndex = new LinkedHashMap<>();
        Pattern              defPat       = Pattern.compile("def\\s+(\\w+)\\s*=");

        for (int i = 0; i < lines.size(); i++) {
            Matcher m = defPat.matcher(lines.get(i));
            if (m.find()) defLineIndex.put(m.group(1), i);
        }

        Set<String> usedVars = new HashSet<>();
        for (String varName : defLineIndex.keySet()) {
            Pattern usePat = Pattern.compile("\\b" + Pattern.quote(varName) + "\\b");
            int     defIdx = defLineIndex.get(varName);
            for (int i = 0; i < lines.size(); i++) {
                if (i == defIdx) continue;
                if (usePat.matcher(lines.get(i)).find()) { usedVars.add(varName); break; }
            }
        }

        List<String> result = new ArrayList<>();
        for (String line : lines) {
            Matcher m = defPat.matcher(line);
            if (m.find() && !usedVars.contains(m.group(1))) {
                logFix("刪除未使用的 def 變數: " + m.group(1));
                continue;
            }
            result.add(line);
        }
        return String.join("\n", result);
    }

    private String removeDuplicateSteps(String content) {
        StringBuilder sb       = new StringBuilder();
        String        lastStep = null;
        for (String line : content.split("\\R", -1)) {
            String t = line.trim();
            if (t.matches("(Given|When|Then|And|But|\\*)\\s+.*")) {
                if (t.equals(lastStep)) { logFix("移除重複步驟: " + t); continue; }
                lastStep = t;
            } else if (!t.isEmpty() && !t.startsWith("|")) {
                lastStep = null;
            }
            sb.append(line).append("\n");
        }
        return sb.toString();
    }

    private String standardizeIndentation(String content) {
        StringBuilder sb      = new StringBuilder();
        boolean       changed = false;

        for (String line : content.split("\\R", -1)) {
            String t = line.trim();
            if (t.isEmpty()) { sb.append("\n"); continue; }

            String newLine;
            if (t.startsWith("Feature:") || t.startsWith("Background:")) {
                newLine = t;                // 0 格
            } else if (isScenarioDeclaration(t)) {
                newLine = "  " + t;         // 2 格
            } else if (t.startsWith("Examples:")) {
                newLine = "    " + t;       // 4 格
            } else if (t.startsWith("|")) {
                newLine = "      " + t;     // 6 格
            } else if (t.matches("(Given|When|Then|And|But|\\*|def)\\s+.*")) {
                newLine = "    " + t;       // 4 格（包含 * url 等 Karate 步驟）
            } else if (t.startsWith("#")) {
                newLine = "  " + t;         // 2 格（純 # 標籤 / 說明行）
            } else {
                newLine = "    " + t;       // 其他 4 格
            }

            if (!line.equals(newLine)) changed = true;
            sb.append(newLine).append("\n");
        }

        if (changed) logFix("統一縮排格式");
        return sb.toString();
    }

    // ════════════════════════════════════════════════════════════════════════
    // 工具
    // ════════════════════════════════════════════════════════════════════════

    private void logFix(String msg) { fixLogLocal.get().add(msg); }

    public List<String> getFixLog() { return new ArrayList<>(fixLogLocal.get()); }

    // ========================================================================
    // v4.6：格式清理（不修改斷言方向）
    // ========================================================================

    /**
     * 只做格式清理，不修改 status code 斷言方向。
     * 用於 Stage 2 DirectFix 後，避免 fixBlockAssertionByName 翻轉結果。
     */
    public FixResult fixFormatOnly(String content) {
        fixLogLocal.get().clear();
        try {
            content = content.replaceAll("(?m)^\\s*---+\\s*.*?---+\\s*$", "");
            content = content.replaceAll("\"\"\"[\\s\\S]*?\"\"\"", "");
            content = fixCommentFormat(content);
            content = cleanExamplesInlineComments(content);
            content = cleanStepInlineComments(content);
            content = fixDoubleQuotedParams(content);
            content = fixExamplesQuotedCells(content);
            content = fixQuotedParamPath(content);
            content = fixOutlinePathAngleBracket(content);
            content = fixInvalidMatchSyntax(content);
            content = content.replaceAll("\\n{3,}", "\n\n");
            content = fixMissingScenarioOutlineDeclaration(content);

            List<Scenario> scenarios = step2_SplitAndProcess(content);
            String result = step3_CombineAndOptimize(scenarios, content);
            List<String> fixes = new ArrayList<>(fixLogLocal.get());
            List<String> realFixes = new ArrayList<>();
            for (String f : fixes) {
                if (!f.equals("移除分隔線亂碼") && !f.equals("移除三引號區塊") && !f.equals("清理多餘空行")) {
                    realFixes.add(f);
                }
            }
            return new FixResult(result, true, realFixes);
        } catch (Exception e) {
            return new FixResult(content, false, new ArrayList<>());
        }
    }

    // ========================================================================
    // v4.6：引號包住的 <param> 路徑段合併成單字串
    // ========================================================================

    /**
     * 把 path 語法中引號包住的 <param> 佔位符合併成單字串格式。
     * 例：path 'breed/', '<breed>/', 'images'  →  path '/breed/<breed>/images'
     */
    // ========================================================================
    // Fix 0: 補上缺失的 Scenario Outline: / Scenario: 宣告
    // ========================================================================

    /**
     * 偵測並補上缺失的 Scenario Outline: / Scenario: 宣告行。
     * LLM 有時直接輸出 Given/When/Then/Examples 而略過標頭，
     * 導致 Karate 報錯 "Only Scenario Outline could have an Examples section"。
     */
    /**
     * ✅ 新增：拆分同一個 Scenario 內包含多組 Given→When→Then→Examples 的情況。
     *
     * 問題：LLM 有時把所有端點的步驟塞在同一個 Scenario Outline 內，
     * 每組步驟之間沒有 Scenario 宣告，導致第二個 Given 之前沒有 Scenario header，
     * Karate parser 報 "extraneous input '\r\n    Given'"。
     *
     * 修正：掃描每個 Scenario 的 buf，一旦發現 Examples: 出現後又遇到新的 Given，
     * 就把後面的內容切出去，補上新的 Scenario Outline / Scenario 宣告。
     */
    private String fixMultipleGivenInScenario(String content) {
        if (content == null || content.isEmpty()) return content;

        String[] lines = content.split("\n", -1);
        StringBuilder out = new StringBuilder();
        int fixed = 0;

        // 狀態機：收集每個 Scenario 的行
        boolean inScenario      = false;
        boolean pastExamples    = false; // 已經看過至少一個 Examples: 了
        boolean pastWhen        = false; // 已經看過 When method 了（無 Examples 的固定路徑也能分割）
        String  scenarioDecl    = "";    // 當前 Scenario 宣告行
        String  scenarioIndent  = "  ";  // 宣告行縮排
        List<String> buf        = new java.util.ArrayList<>();

        for (int i = 0; i < lines.length; i++) {
            String line    = lines[i];
            String trimmed = line.trim();

            // Feature / Background → 直接輸出，重置狀態
            if (trimmed.startsWith("Feature:") || trimmed.startsWith("Background:")) {
                flushBuf(out, buf);
                inScenario = false; pastExamples = false;
                scenarioDecl = ""; buf.clear();
                out.append(line).append("\n");
                continue;
            }

            // #NNN 標籤行 → 直接收進 buf（不觸發分割）
            if (trimmed.matches("#\\d+.*")) {
                buf.add(line);
                continue;
            }

            // Scenario / Scenario Outline 宣告 → flush 舊 buf，開新 Scenario
            if (trimmed.startsWith("Scenario Outline:") || trimmed.startsWith("Scenario:")) {
                flushBuf(out, buf);
                buf.clear();
                inScenario   = true;
                pastExamples = false;
                pastWhen     = false;
                scenarioDecl   = trimmed;
                scenarioIndent = line.substring(0, line.length() - line.stripLeading().length());
                buf.add(line);
                continue;
            }

            // 已在 Scenario 內，且已看過 Examples 或已有 When method，又遇到新的 Given → 分割點
            if (inScenario && (pastExamples || pastWhen)
                    && (trimmed.startsWith("Given ") || trimmed.startsWith("* url"))) {
                // flush 目前的 buf（當前 Scenario 結束）
                flushBuf(out, buf);
                buf.clear();
                fixed++;
                pastWhen = false;

                // 為新區塊推斷 Scenario 宣告（從 path 取名）
                String newName = inferScenarioName(lines, i);
                boolean hasExamplesAhead = hasExamplesAhead(lines, i);
                String newDecl = hasExamplesAhead
                        ? scenarioIndent + "Scenario Outline: " + newName
                        : scenarioIndent + "Scenario: " + newName;
                buf.add(newDecl);
                pastExamples = false;
                scenarioDecl = newDecl.trim();
                buf.add(line);
                continue;
            }

            if (trimmed.startsWith("Examples:") || trimmed.equals("Examples:")) {
                pastExamples = true;
            }
            if (trimmed.startsWith("When method") || trimmed.startsWith("When ")) {
                pastWhen = true;
            }

            buf.add(line);
        }
        flushBuf(out, buf);

        if (fixed > 0) logFix("拆分同一 Scenario 內多組 Given 區塊，補上 Scenario 宣告 " + fixed + " 個");
        return out.toString();
    }

    /** 從第 startIdx 行往後找 Given path，提取路徑末段作為 Scenario 名稱 */
    private String inferScenarioName(String[] lines, int startIdx) {
        for (int i = startIdx; i < Math.min(startIdx + 5, lines.length); i++) {
            String t = lines[i].trim();
            if (t.startsWith("Given path")) {
                java.util.regex.Matcher pm =
                        java.util.regex.Pattern.compile("path\\s+'([^']+)'").matcher(t);
                if (!pm.find())
                    pm = java.util.regex.Pattern.compile("path\\s+\"([^\"]+)\"").matcher(t);
                if (pm.find()) {
                    String p = pm.group(1).replace("<","").replace(">","")
                            .replace("{","").replace("}","");
                    String[] segs = p.split("/");
                    // 找最後一個非空段
                    for (int j = segs.length - 1; j >= 0; j--) {
                        if (!segs[j].isEmpty()) return segs[j];
                    }
                }
            }
        }
        return "auto-generated";
    }

    /** 從第 startIdx 行往後找是否有 Examples: */
    private boolean hasExamplesAhead(String[] lines, int startIdx) {
        for (int i = startIdx; i < Math.min(startIdx + 20, lines.length); i++) {
            String t = lines[i].trim();
            if (t.startsWith("Scenario") ) return false; // 遇到下一個 Scenario 就停
            if (t.startsWith("Examples:")) return true;
        }
        return false;
    }

    private void flushBuf(StringBuilder out, List<String> buf) {
        for (String l : buf) out.append(l).append("\n");
    }

    private String fixMissingScenarioOutlineDeclaration(String content) {
        if (content == null || content.isEmpty()) return content;
        String[] rawLines = content.split("\n");
        StringBuilder out = new StringBuilder();
        boolean inScenario = false;
        boolean bufHasGiven = false;
        boolean bufHasExamples = false;
        String pathHint = "";
        List<String> buf = new java.util.ArrayList<>();

        for (String line : rawLines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("Feature:") || trimmed.startsWith("Background:")) {
                flushScenarioBuf0(out, buf, inScenario, bufHasGiven, bufHasExamples, pathHint);
                buf.clear(); bufHasGiven = false; bufHasExamples = false;
                pathHint = ""; inScenario = false;
                out.append(line).append("\n"); continue;
            }
            if (trimmed.startsWith("Scenario Outline:") || trimmed.startsWith("Scenario:")) {
                flushScenarioBuf0(out, buf, inScenario, bufHasGiven, bufHasExamples, pathHint);
                buf.clear(); bufHasGiven = false; bufHasExamples = false;
                pathHint = ""; inScenario = true;
                buf.add(line); continue;
            }
            if (trimmed.matches("#\\d+.*") && !inScenario) {
                flushScenarioBuf0(out, buf, inScenario, bufHasGiven, bufHasExamples, pathHint);
                buf.clear(); bufHasGiven = false; bufHasExamples = false;
                pathHint = ""; inScenario = false;
                buf.add(line); continue;
            }
            if (pathHint.isEmpty() && trimmed.startsWith("Given path")) {
                java.util.regex.Matcher pm =
                        java.util.regex.Pattern.compile("path\\s+'([^']+)'").matcher(trimmed);
                if (!pm.find())
                    pm = java.util.regex.Pattern.compile("path\\s+\"([^\"]+)\"").matcher(trimmed);
                if (pm.find()) {
                    String p = pm.group(1).replace("<","").replace(">","");
                    String[] segs = p.split("/");
                    pathHint = segs[segs.length - 1];
                }
            }
            if (trimmed.startsWith("Given") || trimmed.startsWith("When") || trimmed.startsWith("And"))
                bufHasGiven = true;
            if (trimmed.startsWith("Examples:") || trimmed.equals("Examples:"))
                bufHasExamples = true;
            buf.add(line);
        }
        flushScenarioBuf0(out, buf, inScenario, bufHasGiven, bufHasExamples, pathHint);
        String result = out.toString();
        int oldCount = countSubstr0(content, "Scenario Outline:") + countSubstr0(content, "\nScenario:");
        int newCount = countSubstr0(result,  "Scenario Outline:") + countSubstr0(result,  "\nScenario:");
        if (newCount > oldCount)
            logFix("補上缺失的 Scenario 宣告 " + (newCount - oldCount) + " 個");
        return result;
    }

    private void flushScenarioBuf0(StringBuilder out, List<String> buf, boolean inScenario,
                                   boolean bufHasGiven, boolean bufHasExamples, String pathHint) {
        if (buf.isEmpty()) return;
        if (!inScenario && bufHasGiven) {
            String name = pathHint.isEmpty() ? "auto-generated" : pathHint;
            boolean isNeg = buf.stream().anyMatch(l -> {
                String t = l.trim().toLowerCase();
                return t.contains("invalid") || t.contains("negative") || t.contains("4xx");
            });
            String suffix = isNeg ? " - negative" : " - positive";
            String decl = bufHasExamples
                    ? "  Scenario Outline: " + name + suffix
                    : "  Scenario: " + name + suffix;
            out.append(decl).append("\n");
        }
        buf.forEach(l -> out.append(l).append("\n"));
    }

    private int countSubstr0(String s, String sub) {
        int count = 0, idx = 0;
        while ((idx = s.indexOf(sub, idx)) != -1) { count++; idx += sub.length(); }
        return count;
    }

    private String fixQuotedParamPath(String content) {
        String[] lines = content.split("\\R", -1);
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            String t = line.trim();
            if (t.matches("(?i)^(Given|When|Then|And|But|\\*)\\s+path\\b.*")
                    && t.contains("<") && t.contains(",")) {
                Matcher pathM = Pattern.compile(
                        "^(\\s*(?:Given|When|Then|And|But|\\*)\\s+path\\s+)(.+)$").matcher(line);
                if (pathM.find()) {
                    String pathPrefix = pathM.group(1);
                    String rest = pathM.group(2).replaceAll("\\s*#.*$", "").trim();
                    boolean hasQuotedAngle = rest.matches(".*'<[^>]+>'.*") || rest.matches(".*\"<[^>]+>\".*");
                    if (hasQuotedAngle) {
                        String[] segs = rest.split(",");
                        StringBuilder merged = new StringBuilder();
                        for (String seg : segs) {
                            String s = seg.trim();
                            if ((s.startsWith("'") && s.endsWith("'")) ||
                                    (s.startsWith("\"") && s.endsWith("\""))) {
                                s = s.substring(1, s.length() - 1);
                            }
                            if (merged.length() > 0 && !merged.toString().endsWith("/") && !s.startsWith("/")) {
                                merged.append("/");
                            }
                            merged.append(s);
                        }
                        String mergedPath = merged.toString();
                        if (!mergedPath.startsWith("/")) mergedPath = "/" + mergedPath;
                        mergedPath = mergedPath.replaceAll("/+$", "");
                        String fixed = pathPrefix + "'" + mergedPath + "'";
                        if (!fixed.equals(line)) {
                            logFix("合併引號路徑段: " + t.substring(0, Math.min(70, t.length())));
                            line = fixed;
                        }
                    }
                }
            }
            sb.append(line).append("\n");
        }
        return sb.toString();
    }

    // ========================================================================
    // v4.7：HTTP 探測結果直接覆蓋斷言
    // ========================================================================

    /**
     * 根據 HttpProbeValidator 的 MISMATCH 結果直接覆蓋腳本中的 status code 斷言。
     * 連線失敗（actualStatusCode == -1）→ 跳過，留給 LLM 處理。
     */
    public FixResult applyProbeResults(String content,
                                       List<HttpProbeValidator.ProbeResult> mismatches) {
        fixLogLocal.get().clear();
        if (mismatches == null || mismatches.isEmpty()) {
            return new FixResult(content, true, new ArrayList<>());
        }

        String result = content;
        for (HttpProbeValidator.ProbeResult r : mismatches) {
            if (r.isConnectionError()) continue;
            if (r.url == null || r.url.contains("<")) continue;

            int actual = r.actualStatusCode;
            String targetFull = classifyFull(actual);
            if (targetFull == null) continue;

            result = replaceMatchInScenario(result, r.scenarioName, actual, targetFull);
        }

        List<String> fixes = new ArrayList<>(fixLogLocal.get());
        return new FixResult(result, true, fixes);
    }

    /** 根據 actual code 回傳對應的全集斷言字串。 */
    private String classifyFull(int code) {
        if (code >= 200 && code < 300)
            return "Then match [200, 201, 202, 204] contains responseStatus";
        if (code >= 400 && code < 500)
            return "Then match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus";
        if (code >= 500)
            return "Then match [500, 503] contains responseStatus";
        return null;
    }

    /**
     * 找到指定 Scenario 名稱的 block，覆蓋其 Then match 行為 targetFull。
     */
    private String replaceMatchInScenario(String content, String scenarioName,
                                          int actual, String targetFull) {
        String[] lines = content.split("\\R", -1);
        boolean inTarget = false;
        int targetStart = -1;
        int targetEnd = lines.length;

        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].trim();
            if (t.startsWith("Scenario") && t.contains(":")) {
                String name = t.replaceFirst("Scenario(?:\\s+Outline)?:\\s*", "").trim();
                name = name.replaceFirst("^#\\d+\\s*", "").trim();
                if (name.equals(scenarioName)) {
                    inTarget = true;
                    targetStart = i;
                } else if (inTarget) {
                    targetEnd = i;
                    inTarget = false;
                }
            }
        }
        if (targetStart < 0) return content;

        boolean replaced = false;
        for (int i = targetStart; i < targetEnd; i++) {
            String t = lines[i].trim();
            if (t.matches("(?i)(Then|And)\\s+match\\s+\\[.*\\]\\s+contains\\s+responseStatus.*")) {
                String indent = lines[i].replaceAll("\\S.*$", "");
                String newLine = indent + targetFull;
                if (!lines[i].trim().equals(targetFull)) {
                    lines[i] = newLine;
                    logFix(String.format("[DirectFix] '%s' actual=%d → %s",
                            scenarioName, actual, targetFull));
                    replaced = true;
                }
                break;
            }
        }
        if (!replaced) return content;
        return String.join("\n", lines);
    }
}