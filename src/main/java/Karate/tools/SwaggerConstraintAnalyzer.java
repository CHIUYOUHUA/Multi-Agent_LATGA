package Karate.tools;

import Prompts.PromptLibrary;
import java.util.*;
import java.util.regex.*;

/**
 * SwaggerConstraintAnalyzer v1.1
 *
 * ✅ v1.1 新增（合併自 EpStrategyDecider）：
 *   - Strategy enum：EP_APPLICABLE / ENUMERATION_ONLY / NO_PARAMS
 *   - EndpointStrategy 資料類別
 *   - decideStrategies(swaggerContent)：規格由 SwaggerSpec 解析，
 *     依 ParamConstraint 的 enum/min/max/minLength/maxLength/pattern/required+type
 *     判斷每個端點的測試生成策略
 *   - buildStrategyPrompt(strategies)：產生結構化 Prompt 段落，
 *     注入 KarateGeneratorGPT 的生成 Prompt，告知 LLM 各端點應使用哪種策略
 *
 * ✅ v1.0 原有（完全保留）：
 * 從 Swagger spec 解析每個 endpoint 的參數約束（parameter constraints），
 * 對 Karate Scenario Outline 的 Examples 表格每一列靜態判斷「有效/無效輸入」，
 * 找出「無效輸入卻斷言 2xx」或「有效輸入卻斷言 4xx」的問題，
 * 完全不需要發送任何 HTTP 請求。
 *
 * 解析的約束類型：
 *   - required：缺少此參數 → 400
 *   - enum：值不在列舉中 → 400 或 404
 *   - minimum / maximum：數值超出範圍 → 400 或 422
 *   - minLength / maxLength：字串長度超出 → 400
 *   - pattern：不符合正則 → 400
 *   - type：類型不符（數字欄傳入字串）→ 400
 *
 * 回報的 issue type：
 *   "等價劃分-Status不符"：無效輸入應回 4xx 但斷言 2xx
 *   "等價劃分-Status不符-正向"：有效輸入應回 2xx 但斷言 4xx
 */
public class SwaggerConstraintAnalyzer {

    // ════════════════════════════════════════════════════════════════════════
    // 資料結構
    // ════════════════════════════════════════════════════════════════════════

    /** 單個參數的約束 */
    public static class ParamConstraint {
        public final String name;
        public final String in;           // path / query / header
        public final boolean required;
        public final String type;         // string / integer / number / boolean
        public final List<String> enumValues;
        public final Double minimum;
        public final Double maximum;
        public final Integer minLength;
        public final Integer maxLength;
        public final String pattern;
        public final String format;       // date / date-time / uuid / email / int32 / int64 ...
        public final boolean exclusiveMinimum;
        public final boolean exclusiveMaximum;
        /** Swagger 寫的 example / examples / default（可能是空的） */
        public final List<String> examples;
        public final String description;
        /** type 是 array：上面的約束都是 items 的，送出時要包成陣列 */
        public final boolean array;
        /** body 的巢狀欄位：在它所屬的物件裡是必填（required 要整條路徑都必填才是 true） */
        public boolean requiredInParent;
        /** enum 裡和欄位自己的約束矛盾、被忽略的值 */
        public final List<String> droppedEnumValues;
        /** Swagger 寫了 nullable: true */
        public boolean nullable;
        /** Swagger 沒有寫，是 Agent 提出、真實 API 確認過的參數 */
        public boolean agentDeclared;

        /** 同樣的參數，但必填與否換成實際確認到的結果。 */
        public ParamConstraint withRequired(boolean newRequired) {
            ParamConstraint c = new ParamConstraint(name, in, newRequired, type, enumValues, minimum, maximum, minLength, maxLength,
                    pattern, format, exclusiveMinimum, exclusiveMaximum, examples, description, array);
            c.requiredInParent = requiredInParent;
            c.nullable = nullable;
            c.agentDeclared = agentDeclared;
            return c;
        }

        public ParamConstraint(String name, String in, boolean required, String type,
                               List<String> enumValues, Double minimum, Double maximum,
                               Integer minLength, Integer maxLength, String pattern) {
            this(name, in, required, type, enumValues, minimum, maximum, minLength, maxLength, pattern,
                    null, false, false, null, null);
        }

        public ParamConstraint(String name, String in, boolean required, String type,
                               List<String> enumValues, Double minimum, Double maximum,
                               Integer minLength, Integer maxLength, String pattern,
                               String format, boolean exclusiveMinimum, boolean exclusiveMaximum,
                               List<String> examples, String description) {
            this(name, in, required, type, enumValues, minimum, maximum, minLength, maxLength, pattern,
                    format, exclusiveMinimum, exclusiveMaximum, examples, description, false);
        }

        public ParamConstraint(String name, String in, boolean required, String type,
                               List<String> enumValues, Double minimum, Double maximum,
                               Integer minLength, Integer maxLength, String pattern,
                               String format, boolean exclusiveMinimum, boolean exclusiveMaximum,
                               List<String> examples, String description, boolean array) {
            this.name       = name;
            this.in         = in;
            this.required   = required;
            this.type       = type;
            this.droppedEnumValues = new ArrayList<>();
            this.enumValues = consistentEnum(enumValues, name, in, type, minimum, maximum, minLength, maxLength,
                    pattern, format, exclusiveMinimum, exclusiveMaximum);
            this.minimum    = minimum;
            this.maximum    = maximum;
            this.minLength  = minLength;
            this.maxLength  = maxLength;
            this.pattern    = pattern;
            this.format     = format;
            this.exclusiveMinimum = exclusiveMinimum;
            this.exclusiveMaximum = exclusiveMaximum;
            this.examples   = examples != null ? examples : new ArrayList<>();
            this.description = description == null ? "" : description;
            this.array      = array;
        }

        /**
         * enum 列的值如果違反同一個欄位的 type、範圍或 format（例如 integer 的 enum 裡有 "invalid"），
         * 或是空白，代表這份 Swagger 被污染了，這些值不能當合法值用。
         */
        private List<String> consistentEnum(List<String> values, String name, String in, String type, Double minimum, Double maximum,
                                             Integer minLength, Integer maxLength, String pattern, String format,
                                             boolean exclusiveMinimum, boolean exclusiveMaximum) {
            if (values == null || values.isEmpty()) return new ArrayList<>();
            ParamConstraint withoutEnum = new ParamConstraint(name, in, false, type, null, minimum, maximum, minLength, maxLength,
                    pattern, format, exclusiveMinimum, exclusiveMaximum, null, null);
            List<String> kept = new ArrayList<>();
            for (String v : values) {
                if (v != null && !v.isBlank() && withoutEnum.validate(v) == null) kept.add(v);
                else if (v != null) droppedEnumValues.add(v.isBlank() ? "(空白)" : v);
            }
            return kept;
        }

        /**
         * 判斷給定的值是否符合此參數的約束。
         * 空值（null、空字串）在 required=true 時是非法的。
         *
         * @return null = 合法，String = 違反約束的說明
         */
        public String validate(String value) {
            if (SpecialValues.NULL.equals(value) && nullable) return null;
            boolean isEmpty = value == null || value.trim().isEmpty() || SpecialValues.isToken(value);

            if (isEmpty) {
                if (required) return "必填參數為空值";
                // 空字串是有送出的值，要符合長度下限；null 和不帶欄位才是選填可以省略的
                if (value != null && !SpecialValues.isToken(value) && minLength != null && value.length() < minLength)
                    return "長度 " + value.length() + " 小於最小長度 " + minLength;
                return null;
            }

            String v = value.trim();

            // enum 約束（API 的列舉值區分大小寫）
            if (!enumValues.isEmpty() && !enumValues.contains(v))
                return "值 '" + v + "' 不在允許的列舉中：" + enumValues;

            // 型別與數值約束
            if ("integer".equals(type) && !v.matches("[-+]?\\d+"))
                return "值 '" + v + "' 不是合法的 integer";
            if ("boolean".equals(type) && !v.equals("true") && !v.equals("false"))
                return "值 '" + v + "' 不是合法的 boolean";
            if ("integer".equals(type) || "number".equals(type)) {
                try {
                    double num = Double.parseDouble(v);
                    if (minimum != null && (exclusiveMinimum ? num <= minimum : num < minimum))
                        return "值 " + v + (exclusiveMinimum ? " 必須大於 " : " 小於最小值 ") + plain(minimum);
                    if (maximum != null && (exclusiveMaximum ? num >= maximum : num > maximum))
                        return "值 " + v + (exclusiveMaximum ? " 必須小於 " : " 大於最大值 ") + plain(maximum);
                } catch (NumberFormatException e) {
                    return "值 '" + v + "' 不是合法的 " + type;
                }
            }

            // 字串長度約束
            if (minLength != null && v.length() < minLength)
                return "長度 " + v.length() + " 小於最小長度 " + minLength;
            if (maxLength != null && v.length() > maxLength)
                return "長度 " + v.length() + " 大於最大長度 " + maxLength;

            // pattern 約束：OpenAPI 的 pattern 是「沒有錨點就比對子字串」，不是整串比對
            if (pattern != null && !pattern.isEmpty()) {
                try {
                    if (!Pattern.compile(pattern).matcher(v).find())
                        return "值 '" + v + "' 不符合格式 " + pattern;
                } catch (PatternSyntaxException ignored) {}
            }

            return validateFormat(v);
        }

        private String validateFormat(String v) {
            if (format == null) return null;
            try {
                switch (format) {
                    case "date":      java.time.LocalDate.parse(v); return null;
                    case "date-time": java.time.OffsetDateTime.parse(v); return null;
                    case "uuid":      java.util.UUID.fromString(v); return v.length() == 36 ? null : "不是合法的 uuid";
                    case "int32":     Integer.parseInt(v); return null;
                    case "int64":     Long.parseLong(v); return null;
                    case "email":     return v.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+") ? null : "值 '" + v + "' 不是合法的 email";
                    default:          return null;
                }
            } catch (RuntimeException e) {
                return "值 '" + v + "' 不符合 format " + format;
            }
        }

        private static String plain(double d) {
            return d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d);
        }
    }

    /** 問題回報 */
    public static class ConstraintIssue {
        public final String scenarioName;
        public final String type;
        public final String description;
        public final String suggestion;

        public ConstraintIssue(String scenarioName, String type,
                               String description, String suggestion) {
            this.scenarioName = scenarioName;
            this.type         = type;
            this.description  = description;
            this.suggestion   = suggestion;
        }

        @Override
        public String toString() {
            return String.format("[%s] %s: %s", type, scenarioName, description);
        }
    }

    public static class AnalysisResult {
        public final List<ConstraintIssue> issues;

        public AnalysisResult(List<ConstraintIssue> issues) {
            this.issues = Collections.unmodifiableList(new ArrayList<>(issues));
        }

        public boolean hasIssues() { return !issues.isEmpty(); }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 主入口
    // ════════════════════════════════════════════════════════════════════════

    public AnalysisResult analyze(String karateFeature, String swaggerContent) {
        List<ConstraintIssue> issues = new ArrayList<>();

        if (swaggerContent == null || swaggerContent.trim().isEmpty()) return new AnalysisResult(issues);

        // 1. 解析 Swagger parameters
        Map<String, List<ParamConstraint>> endpointParams = new LinkedHashMap<>();
        for (SwaggerSpec.Endpoint ep : SwaggerSpec.parse(swaggerContent).endpoints())
            if (!ep.params.isEmpty()) endpointParams.put(ep.key, ep.params);

        if (endpointParams.isEmpty()) return new AnalysisResult(issues);
        System.out.println(String.format("     解析到 %d 個 endpoint 的參數約束", endpointParams.size()));

        // 2. 掃描 Karate Scenario Outline
        issues.addAll(analyzeKarateOutlines(karateFeature, endpointParams));

        return new AnalysisResult(issues);
    }


    // ════════════════════════════════════════════════════════════════════════
    // Karate Outline 分析：對每列 Examples 判斷有效/無效
    // ════════════════════════════════════════════════════════════════════════

    private List<ConstraintIssue> analyzeKarateOutlines(String karateFeature,
                                                        Map<String, List<ParamConstraint>> endpointParams) {
        List<ConstraintIssue> issues = new ArrayList<>();
        String[] lines = karateFeature.split("\\R");

        String scenarioName = null;
        boolean inOutline = false;
        String currentPath = null;
        String currentMethod = null;
        List<String> exHeaders = new ArrayList<>();
        List<List<String>> exRows = new ArrayList<>();
        List<Integer> assertedStatuses = new ArrayList<>();
        boolean hasDynStatus = false;

        Pattern scenarioPat  = Pattern.compile("Scenario(?:\\s+Outline)?:\\s*(.+)");
        Pattern pathPat      = Pattern.compile("^\\s*(?:Given|And|\\*)\\s+path\\s+(.+)$");
        Pattern methodPat    = Pattern.compile("^\\s*(?:When|And|\\*)\\s+method\\s+(\\w+)");
        Pattern statusPat    = Pattern.compile("^\\s*(?:Then|And|\\*)\\s+status\\s+(\\d+)\\s*$");
        Pattern matchListPat = Pattern.compile("match\\s+\\[([\\d,\\s]+)\\]\\s+contains\\s+responseStatus");
        Pattern dynStatusPat = Pattern.compile("^\\s*(?:Then|And|\\*)\\s+status\\s+<[^>]+>\\s*$");

        for (String line : lines) {
            String t = line.trim();

            Matcher scM = scenarioPat.matcher(t);
            if (scM.find()) {
                // 處理上一個 Scenario Outline
                if (inOutline && scenarioName != null && !exHeaders.isEmpty() && !exRows.isEmpty()) {
                    analyzeOneOutline(scenarioName, currentPath, currentMethod,
                            exHeaders, exRows, assertedStatuses, hasDynStatus,
                            endpointParams, issues);
                }
                scenarioName     = scM.group(1).trim();
                inOutline        = t.contains("Outline");
                currentPath      = null;
                currentMethod    = null;
                exHeaders        = new ArrayList<>();
                exRows           = new ArrayList<>();
                assertedStatuses = new ArrayList<>();
                hasDynStatus     = false;
                continue;
            }

            if (!inOutline || scenarioName == null) continue;

            // path
            Matcher pm = pathPat.matcher(line);
            if (pm.find()) { currentPath = buildNormalizedPath(pm.group(1).trim()); continue; }

            // method
            Matcher mm = methodPat.matcher(line);
            if (mm.find()) { currentMethod = mm.group(1).toUpperCase(); continue; }

            // 動態 status
            if (dynStatusPat.matcher(line).find()) { hasDynStatus = true; continue; }

            // Then status N
            Matcher sm = statusPat.matcher(line);
            if (sm.find()) { try { assertedStatuses.add(Integer.parseInt(sm.group(1))); } catch (Exception e) {} continue; }

            // match [...] contains responseStatus
            Matcher mlm = matchListPat.matcher(t);
            if (mlm.find()) {
                for (String s : mlm.group(1).split(",")) {
                    try { assertedStatuses.add(Integer.parseInt(s.trim())); } catch (Exception e) {}
                }
                continue;
            }

            // Examples 表格
            if (t.startsWith("|")) {
                List<String> cells = splitRow(t);
                if (exHeaders.isEmpty()) exHeaders = cells;
                else exRows.add(cells);
            }
        }

        // 最後一個
        if (inOutline && scenarioName != null && !exHeaders.isEmpty() && !exRows.isEmpty()) {
            analyzeOneOutline(scenarioName, currentPath, currentMethod,
                    exHeaders, exRows, assertedStatuses, hasDynStatus,
                    endpointParams, issues);
        }

        return issues;
    }

    private void analyzeOneOutline(String scenarioName, String path, String method,
                                   List<String> headers, List<List<String>> rows,
                                   List<Integer> assertedStatuses, boolean hasDynStatus,
                                   Map<String, List<ParamConstraint>> endpointParams,
                                   List<ConstraintIssue> issues) {
        // 動態 status → 無法靜態比對
        if (hasDynStatus || path == null || method == null) return;

        // 找對應的 endpoint 參數約束
        List<ParamConstraint> constraints = findConstraints(method + " " + path, endpointParams);
        if (constraints == null || constraints.isEmpty()) return;

        // 對每一列 Examples 判斷有效/無效
        List<String> invalidRows = new ArrayList<>();
        List<String> validRows   = new ArrayList<>();

        for (List<String> row : rows) {
            Map<String, String> binding = bindRow(headers, row);
            List<String> violations = new ArrayList<>();

            for (ParamConstraint c : constraints) {
                String value = binding.get(c.name);
                String violation = c.validate(value);
                if (violation != null) violations.add(c.name + ": " + violation);
            }

            String rowStr = row.toString();
            if (violations.isEmpty()) validRows.add(rowStr);
            else invalidRows.add(rowStr + " [" + String.join(", ", violations) + "]");
        }

        if (invalidRows.isEmpty() && validRows.isEmpty()) return;

        // 判斷斷言的 status 是否合理
        boolean assertsOnly2xx = !assertedStatuses.isEmpty() &&
                assertedStatuses.stream().allMatch(s -> s >= 200 && s < 300);
        boolean assertsOnly4xx = !assertedStatuses.isEmpty() &&
                assertedStatuses.stream().allMatch(s -> s >= 400);

        // 問題1：有無效輸入，但全部斷言 2xx
        if (!invalidRows.isEmpty() && assertsOnly2xx) {
            issues.add(new ConstraintIssue(
                    scenarioName,
                    "等價劃分-Status不符",
                    String.format(
                            "Scenario Outline 包含 %d 列無效輸入，但所有 status 斷言都是 %s（2xx）。" +
                                    "無效輸入應回傳 4xx（如 400/404/422）。無效列：%s",
                            invalidRows.size(), assertedStatuses, invalidRows),
                    "請拆分 Outline 為正向（2xx）和負向（4xx）兩個，或加入 expectedStatus 欄使用 match [...] contains responseStatus"
            ));
        }

        // 問題2：只有有效輸入，但全部斷言 4xx（LLM 把正向測試斷言成錯誤）
        if (!validRows.isEmpty() && invalidRows.isEmpty() && assertsOnly4xx) {
            issues.add(new ConstraintIssue(
                    scenarioName,
                    "等價劃分-Status不符-正向",
                    String.format(
                            "Scenario Outline 的輸入全部符合 Swagger 約束（有效輸入），" +
                                    "但 status 斷言為 %s（4xx）。有效輸入應回傳 2xx。",
                            assertedStatuses),
                    "請將 status 改為 2xx，例如：Then status 200"
            ));
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 工具方法
    // ════════════════════════════════════════════════════════════════════════

    private List<ParamConstraint> findConstraints(String endpointKey,
                                                  Map<String, List<ParamConstraint>> map) {
        if (map.containsKey(endpointKey)) return map.get(endpointKey);
        // 路徑參數匹配（/api/v3/{id} vs /api/v3/1）
        String[] kp = endpointKey.split(" ", 2);
        if (kp.length != 2) return null;
        for (Map.Entry<String, List<ParamConstraint>> e : map.entrySet()) {
            String[] ep = e.getKey().split(" ", 2);
            if (ep.length == 2 && ep[0].equals(kp[0]) && pathsMatch(kp[1], ep[1]))
                return e.getValue();
        }
        return null;
    }

    /** 把 Examples header + row 組成 Map<paramName, value> */
    private Map<String, String> bindRow(List<String> headers, List<String> row) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < Math.min(headers.size(), row.size()); i++) {
            m.put(headers.get(i).trim(), row.get(i).trim());
        }
        return m;
    }

    private List<String> splitRow(String row) {
        List<String> cells = new ArrayList<>();
        for (String cell : row.split("\\|")) {
            String c = cell.trim();
            if (!c.isEmpty()) cells.add(c);
        }
        return cells;
    }

    /** 把 path 步驟的引數字串轉換成 Swagger 風格路徑（<param> → {param}） */
    private String buildNormalizedPath(String argsStr) {
        StringBuilder sb = new StringBuilder();
        for (String token : argsStr.split(",")) {
            token = token.trim()
                    .replaceAll("^'<([^>]+)>'$", "{$1}")
                    .replaceAll("^<([^>]+)>$",   "{$1}")
                    .replaceAll("^'([^']*)'$",    "$1")
                    .replaceAll("^\"|\"$",        "");
            if (token.isEmpty()) continue;
            if (!token.startsWith("/")) sb.append("/");
            sb.append(token);
        }
        String result = sb.toString().replaceAll("//+", "/");
        if (!result.startsWith("/")) result = "/" + result;
        return result;
    }

    private boolean pathsMatch(String a, String b) {
        if (a.equals(b)) return true;
        String[] ap = a.split("/"), bp = b.split("/");
        if (ap.length != bp.length) return false;
        for (int i = 0; i < ap.length; i++) {
            boolean aParam = ap[i].matches("\\{[^}]+}") || ap[i].matches("<[^>]+>");
            boolean bParam = bp[i].matches("\\{[^}]+}") || bp[i].matches("<[^>]+>");
            if (!aParam && !bParam && !ap[i].equals(bp[i])) return false;
        }
        return true;
    }

    // ════════════════════════════════════════════════════════════════════════
    // EP 策略決策（v1.1 合併自 EpStrategyDecider）
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 測試生成策略。
     *   EP_APPLICABLE    — 端點有明確參數約束，可進行等價劃分。
     *                      LLM 應同時生成正向 Outline（邊界值）+ 4xx 負向 Outline（違反約束的值）。
     *   ENUMERATION_ONLY — 端點有參數，但全部缺乏約束（bare type: string）。
     *                      LLM 生成正向 Outline（代表性值）+ 4xx 負向 Outline（明顯無效的值）。
     *   NO_PARAMS        — 固定路徑，無任何路徑或查詢參數。
     *                      LLM 生成一個正向 Scenario（非 Outline）。
     */
    public enum Strategy {
        EP_APPLICABLE, ENUMERATION_ONLY, NO_PARAMS
    }

    /** 單個端點的策略決策結果。 */
    public static class EndpointStrategy {
        public final String endpointKey;          // "GET /resources/{id}/images"
        public final Strategy strategy;
        public final List<String> constrainedParams;   // 有約束的參數（EP_APPLICABLE 時填入）
        public final List<String> unconstrainedParams; // 無約束的參數（ENUMERATION_ONLY 時填入）
        public final String rationale;            // 給 LLM 的說明

        public EndpointStrategy(String endpointKey, Strategy strategy,
                                List<String> constrainedParams,
                                List<String> unconstrainedParams,
                                String rationale) {
            this.endpointKey         = endpointKey;
            this.strategy            = strategy;
            this.constrainedParams   = Collections.unmodifiableList(constrainedParams);
            this.unconstrainedParams = Collections.unmodifiableList(unconstrainedParams);
            this.rationale           = rationale;
        }
    }

    /**
     * 分析 Swagger 中每個端點，決定測試生成策略。
     *
     * 端點與參數來自 SwaggerSpec（路徑模板裡沒宣告的參數也會出現，視為無約束的字串），
     * 再依 ParamConstraint 的約束欄位判斷策略。
     *
     * @param swaggerContent Swagger/OpenAPI JSON 或 YAML 全文
     * @return Map&lt;"METHOD /path", EndpointStrategy&gt;（依 Swagger 端點順序）
     */
    public Map<String, EndpointStrategy> decideStrategies(String swaggerContent) {
        Map<String, EndpointStrategy> result = new LinkedHashMap<>();
        if (swaggerContent == null || swaggerContent.isBlank()) return result;

        SwaggerSpec spec = SwaggerSpec.parse(swaggerContent);
        if (!spec.isValid()) {
            System.err.println("   [SwaggerSpec] 規格解析失敗: " + spec.parseError());
            return result;
        }

        // 對每個端點決定策略
        for (SwaggerSpec.Endpoint ep : spec.endpoints()) {
            String endpointKey = ep.key;
            List<ParamConstraint> params = ep.params;

            if (params.isEmpty()) {
                result.put(endpointKey, new EndpointStrategy(
                        endpointKey, Strategy.NO_PARAMS,
                        Collections.emptyList(), Collections.emptyList(),
                        "固定路徑，Swagger 未宣告任何路徑、查詢或 body 參數"));
                continue;
            }

            // 分類有約束 vs 無約束的參數
            List<String> constrained   = new ArrayList<>();
            List<String> unconstrained = new ArrayList<>();
            for (ParamConstraint pc : params) {
                if (hasConstraint(pc)) constrained.add(pc.name);
                else                  unconstrained.add(pc.name);
            }

            if (!constrained.isEmpty()) {
                result.put(endpointKey, new EndpointStrategy(
                        endpointKey, Strategy.EP_APPLICABLE,
                        constrained, unconstrained,
                        buildEpRationale(constrained, params)));
            } else {
                result.put(endpointKey, new EndpointStrategy(
                        endpointKey, Strategy.ENUMERATION_ONLY,
                        Collections.emptyList(), unconstrained,
                        "所有參數（" + String.join(", ", unconstrained)
                                + "）均無 enum/min/max/pattern 等約束，無法進行等價劃分"));
            }
        }

        return result;
    }

    /**
     * 根據策略決策結果，建立注入 LLM 的 Prompt 說明段落。
     */
    public String buildStrategyPrompt(Map<String, EndpointStrategy> strategies) {
        if (strategies.isEmpty()) return "";

        long epCount   = strategies.values().stream().filter(s -> s.strategy == Strategy.EP_APPLICABLE).count();
        long enumCount = strategies.values().stream().filter(s -> s.strategy == Strategy.ENUMERATION_ONLY).count();
        long noneCount = strategies.values().stream().filter(s -> s.strategy == Strategy.NO_PARAMS).count();

        StringBuilder sb = new StringBuilder();
        sb.append(PromptLibrary.render("karate/strategy", "part01", "value1", strategies.size(), "epCount", epCount, "enumCount", enumCount, "noneCount", noneCount));

        // Strategy A: EP_APPLICABLE
        List<EndpointStrategy> epList = strategies.values().stream()
                .filter(s -> s.strategy == Strategy.EP_APPLICABLE).collect(java.util.stream.Collectors.toList());
        if (!epList.isEmpty()) {
            sb.append(PromptLibrary.get("karate/strategy", "part02"));
            for (EndpointStrategy s : epList) {
                sb.append(PromptLibrary.render("karate/strategy", "part03", "s_endpointKey", s.endpointKey));
                if (!s.constrainedParams.isEmpty())
                    sb.append(PromptLibrary.render("karate/strategy", "part04", "value1", String.join(", ", s.constrainedParams)));
                if (!s.unconstrainedParams.isEmpty())
                    sb.append(PromptLibrary.render("karate/strategy", "part05", "value1", String.join(", ", s.unconstrainedParams)));
                sb.append(PromptLibrary.render("karate/strategy", "part06", "s_rationale", s.rationale));
            }
            sb.append(PromptLibrary.get("karate/strategy", "part07"));
        }

        // Strategy B: ENUMERATION_ONLY
        List<EndpointStrategy> enumList = strategies.values().stream()
                .filter(s -> s.strategy == Strategy.ENUMERATION_ONLY).collect(java.util.stream.Collectors.toList());
        if (!enumList.isEmpty()) {
            sb.append(PromptLibrary.get("karate/strategy", "part08"));
            for (EndpointStrategy s : enumList) {
                sb.append(PromptLibrary.render("karate/strategy", "part09", "s_endpointKey", s.endpointKey));
                if (!s.unconstrainedParams.isEmpty())
                    sb.append(PromptLibrary.render("karate/strategy", "part10", "value1", String.join(", ", s.unconstrainedParams)));
                sb.append(PromptLibrary.render("karate/strategy", "part11", "s_rationale", s.rationale));
            }
            sb.append(PromptLibrary.get("karate/strategy", "part12"));
        }

        // Strategy C: NO_PARAMS
        List<EndpointStrategy> noParamList = strategies.values().stream()
                .filter(s -> s.strategy == Strategy.NO_PARAMS).collect(java.util.stream.Collectors.toList());
        if (!noParamList.isEmpty()) {
            sb.append(PromptLibrary.get("karate/strategy", "part13"));
            for (EndpointStrategy s : noParamList) {
                sb.append(PromptLibrary.render("karate/strategy", "part14", "s_endpointKey", s.endpointKey));
            }
            sb.append(PromptLibrary.get("karate/strategy", "part15"));
        }

        sb.append(PromptLibrary.get("karate/strategy", "part16"));
        return sb.toString();
    }

    // ─── EP 策略輔助方法 ──────────────────────────────────────────────────

    /** 判斷 ParamConstraint 是否有任何約束（可用於等價劃分）。 */
    private boolean hasConstraint(ParamConstraint pc) {
        if (pc.enumValues != null && !pc.enumValues.isEmpty()) return true;
        if (pc.minimum  != null || pc.maximum  != null)        return true;
        if (pc.minLength != null || pc.maxLength != null)      return true;
        if (pc.pattern  != null && !pc.pattern.isEmpty())      return true;
        if (pc.format   != null && !pc.format.isEmpty())       return true;
        // required + 非純 string type → 可生成 missing required 的負向測試
        return pc.required && !"string".equals(pc.type);
    }

    /** 建立 EP 策略說明（列出每個有約束參數的約束類型）。 */
    private String buildEpRationale(List<String> constrainedNames, List<ParamConstraint> params) {
        StringBuilder sb = new StringBuilder();
        for (ParamConstraint pc : params) {
            if (!constrainedNames.contains(pc.name)) continue;
            List<String> details = new ArrayList<>();
            if (pc.enumValues != null && !pc.enumValues.isEmpty())
                details.add("enum:" + pc.enumValues);
            if (pc.minimum != null) details.add("min:" + pc.minimum.intValue());
            if (pc.maximum != null) details.add("max:" + pc.maximum.intValue());
            if (pc.minLength != null) details.add("minLen:" + pc.minLength);
            if (pc.maxLength != null) details.add("maxLen:" + pc.maxLength);
            if (pc.pattern != null && !pc.pattern.isEmpty())
                details.add("pattern");
            if (pc.required && !"string".equals(pc.type))
                details.add("required+" + pc.type);
            sb.append(pc.name).append("(").append(String.join(",", details)).append(") ");
        }
        return sb.toString().trim();
    }

}