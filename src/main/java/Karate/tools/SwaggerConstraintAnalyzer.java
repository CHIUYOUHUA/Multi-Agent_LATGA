package Karate.tools;

import java.util.*;
import java.util.regex.*;

/**
 * SwaggerConstraintAnalyzer v1.1
 *
 * ✅ v1.1 新增（合併自 EpStrategyDecider）：
 *   - Strategy enum：EP_APPLICABLE / ENUMERATION_ONLY / NO_PARAMS
 *   - EndpointStrategy 資料類別
 *   - decideStrategies(swaggerContent)：複用既有 parseParamsJson/Yaml，
 *     依 ParamConstraint 的 enum/min/max/minLength/maxLength/pattern/required+type
 *     判斷每個端點的測試生成策略
 *   - buildStrategyPrompt(strategies)：產生結構化 Prompt 段落，
 *     注入 KarateGeneratorGPT 的生成 Prompt，告知 LLM 各端點應使用哪種策略
 *   - extractAllEndpointKeys()：補足 parseParamsJson/Yaml 只收錄有 parameters
 *     端點的缺口，確保固定路徑端點也能被判斷為 NO_PARAMS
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

        public ParamConstraint(String name, String in, boolean required, String type,
                               List<String> enumValues, Double minimum, Double maximum,
                               Integer minLength, Integer maxLength, String pattern) {
            this.name       = name;
            this.in         = in;
            this.required   = required;
            this.type       = type;
            this.enumValues = enumValues != null ? enumValues : new ArrayList<>();
            this.minimum    = minimum;
            this.maximum    = maximum;
            this.minLength  = minLength;
            this.maxLength  = maxLength;
            this.pattern    = pattern;
        }

        /**
         * 判斷給定的值是否符合此參數的約束。
         * 空值（null、空字串）在 required=true 時是非法的。
         *
         * @return null = 合法，String = 違反約束的說明
         */
        public String validate(String value) {
            boolean isEmpty = value == null || value.trim().isEmpty();

            if (isEmpty) {
                return required ? "必填參數為空值" : null;
            }

            String v = value.trim();

            // enum 約束
            if (!enumValues.isEmpty()) {
                boolean found = enumValues.stream().anyMatch(e -> e.equalsIgnoreCase(v));
                if (!found) return "值 '" + v + "' 不在允許的列舉中：" + enumValues;
            }

            // 數值約束
            if ("integer".equals(type) || "number".equals(type)) {
                try {
                    double num = Double.parseDouble(v);
                    if (minimum != null && num < minimum)
                        return "值 " + v + " 小於最小值 " + minimum.intValue();
                    if (maximum != null && num > maximum)
                        return "值 " + v + " 大於最大值 " + maximum.intValue();
                } catch (NumberFormatException e) {
                    return "值 '" + v + "' 不是合法的 " + type;
                }
            }

            // 字串長度約束
            if (minLength != null && v.length() < minLength)
                return "長度 " + v.length() + " 小於最小長度 " + minLength;
            if (maxLength != null && v.length() > maxLength)
                return "長度 " + v.length() + " 大於最大長度 " + maxLength;

            // pattern 約束
            if (pattern != null && !pattern.isEmpty()) {
                try {
                    if (!v.matches(pattern))
                        return "值 '" + v + "' 不符合格式 " + pattern;
                } catch (Exception ignored) {}
            }

            return null; // 合法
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
        boolean isJson = swaggerContent.trim().startsWith("{");
        Map<String, List<ParamConstraint>> endpointParams = isJson
                ? parseParamsJson(swaggerContent)
                : parseParamsYaml(swaggerContent);

        if (endpointParams.isEmpty()) return new AnalysisResult(issues);
        System.out.println(String.format("     解析到 %d 個 endpoint 的參數約束", endpointParams.size()));

        // 2. 掃描 Karate Scenario Outline
        issues.addAll(analyzeKarateOutlines(karateFeature, endpointParams));

        return new AnalysisResult(issues);
    }

    // ════════════════════════════════════════════════════════════════════════
    // Swagger 解析：提取每個 endpoint 的 parameters
    // ════════════════════════════════════════════════════════════════════════

    /** JSON 格式解析 */
    private Map<String, List<ParamConstraint>> parseParamsJson(String swagger) {
        Map<String, List<ParamConstraint>> result = new LinkedHashMap<>();

        int pathsIdx = swagger.indexOf("\"paths\"");
        if (pathsIdx < 0) return result;

        // 找每個 path
        Pattern pathPat = Pattern.compile("\"(/[a-zA-Z0-9/_{}\\-\\.~%+]*)\"\\s*:");
        Matcher pathM = pathPat.matcher(swagger.substring(pathsIdx));

        while (pathM.find()) {
            String path = pathM.group(1);
            int blockStart = pathsIdx + pathM.end();
            String pathBlock = extractBraceBlock(swagger, blockStart, 6000);

            // 找每個 HTTP method
            for (String method : new String[]{"get","post","put","delete","patch"}) {
                Pattern mPat = Pattern.compile("\"" + method + "\"\\s*:\\s*\\{",
                        Pattern.CASE_INSENSITIVE);
                Matcher mM = mPat.matcher(pathBlock);
                if (!mM.find()) continue;

                String opBlock = extractBraceBlock(pathBlock, mM.end() - 1, 3000);
                List<ParamConstraint> params = extractParamsFromJson(opBlock);
                if (!params.isEmpty()) {
                    result.put(method.toUpperCase() + " " + path, params);
                }
            }
        }
        return result;
    }

    private List<ParamConstraint> extractParamsFromJson(String operationJson) {
        List<ParamConstraint> params = new ArrayList<>();

        // 找 "parameters": [...]
        int paramIdx = operationJson.indexOf("\"parameters\"");
        if (paramIdx < 0) return params;

        int arrStart = operationJson.indexOf('[', paramIdx);
        if (arrStart < 0) return params;

        String arrBlock = extractBracketBlock(operationJson, arrStart, 3000);

        // 每個 { } 是一個 parameter 物件
        int depth = 0, start = -1;
        for (int i = 0; i < arrBlock.length(); i++) {
            char c = arrBlock.charAt(i);
            if (c == '{') { if (depth == 0) start = i; depth++; }
            else if (c == '}') {
                depth--;
                if (depth == 0 && start >= 0) {
                    String paramObj = arrBlock.substring(start, i + 1);
                    ParamConstraint pc = parseOneParamJson(paramObj);
                    if (pc != null) params.add(pc);
                    start = -1;
                }
            }
        }
        return params;
    }

    private ParamConstraint parseOneParamJson(String obj) {
        String name     = jsonStr(obj, "name");
        String in       = jsonStr(obj, "in");
        boolean req     = obj.contains("\"required\"\\s*:\\s*true") ||
                Pattern.compile("\"required\"\\s*:\\s*true").matcher(obj).find();
        String type     = jsonStr(obj, "type");
        if (type == null) type = jsonStr(obj, "format"); // fallback

        List<String> enumVals = jsonStrArray(obj, "enum");
        Double min = jsonDouble(obj, "minimum");
        Double max = jsonDouble(obj, "maximum");
        Integer minLen = jsonInt(obj, "minLength");
        Integer maxLen = jsonInt(obj, "maxLength");
        String pat = jsonStr(obj, "pattern");

        if (name == null || in == null) return null;
        return new ParamConstraint(name, in, req, type, enumVals, min, max, minLen, maxLen, pat);
    }

    /** YAML 格式解析（行掃描） */
    private Map<String, List<ParamConstraint>> parseParamsYaml(String swagger) {
        Map<String, List<ParamConstraint>> result = new LinkedHashMap<>();
        String[] lines = swagger.split("\\R");

        boolean inPaths = false;
        String currentPath = null;
        String currentMethod = null;
        boolean inParameters = false;
        boolean inParamItem = false;
        boolean inSchema = false;

        // 當前解析的 param 欄位
        String pName = null, pIn = null, pType = null, pPattern = null;
        boolean pRequired = false;
        List<String> pEnum = new ArrayList<>();
        Double pMin = null, pMax = null;
        Integer pMinLen = null, pMaxLen = null;
        List<ParamConstraint> currentParams = new ArrayList<>();

        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;

            int indent = countIndent(line);

            if (trimmed.equals("paths:")) { inPaths = true; continue; }
            if (inPaths && indent == 0) { inPaths = false; }
            if (!inPaths) continue;

            // path（indent 2）
            if (indent == 2 && trimmed.endsWith(":") && trimmed.startsWith("/")) {
                saveParamIfNeeded(pName, pIn, pRequired, pType, pEnum, pMin, pMax,
                        pMinLen, pMaxLen, pPattern, currentParams);
                if (currentPath != null && currentMethod != null && !currentParams.isEmpty()) {
                    result.put(currentMethod + " " + currentPath, new ArrayList<>(currentParams));
                }
                currentPath = trimmed.substring(0, trimmed.length() - 1).trim();
                currentMethod = null;
                inParameters = false;
                currentParams = new ArrayList<>();
                pName = pIn = pType = pPattern = null; pRequired = false;
                pEnum = new ArrayList<>(); pMin = pMax = null; pMinLen = pMaxLen = null;
                continue;
            }

            // HTTP method（indent 4）
            if (indent == 4 && trimmed.endsWith(":")) {
                String m = trimmed.substring(0, trimmed.length() - 1).toLowerCase();
                if (m.matches("get|post|put|delete|patch")) {
                    saveParamIfNeeded(pName, pIn, pRequired, pType, pEnum, pMin, pMax,
                            pMinLen, pMaxLen, pPattern, currentParams);
                    if (currentPath != null && currentMethod != null && !currentParams.isEmpty()) {
                        result.put(currentMethod + " " + currentPath, new ArrayList<>(currentParams));
                    }
                    currentMethod = m.toUpperCase();
                    inParameters = false;
                    currentParams = new ArrayList<>();
                    pName = pIn = pType = pPattern = null; pRequired = false;
                    pEnum = new ArrayList<>(); pMin = pMax = null; pMinLen = pMaxLen = null;
                }
                continue;
            }

            if (indent == 6 && trimmed.equals("parameters:")) { inParameters = true; continue; }
            if (indent <= 4) inParameters = false;
            if (!inParameters) continue;

            // 新的 parameter item（- name: ...  或  - in: ...）
            if (trimmed.startsWith("- ")) {
                saveParamIfNeeded(pName, pIn, pRequired, pType, pEnum, pMin, pMax,
                        pMinLen, pMaxLen, pPattern, currentParams);
                pName = pIn = pType = pPattern = null; pRequired = false;
                pEnum = new ArrayList<>(); pMin = pMax = null; pMinLen = pMaxLen = null;
                inParamItem = true;
                inSchema = false;
                // 同一行可能有 name
                String rest = trimmed.substring(2).trim();
                if (rest.startsWith("name:")) pName = rest.substring(5).trim().replaceAll("^['\"]|['\"]$", "");
                else if (rest.startsWith("in:")) pIn = rest.substring(3).trim().replaceAll("^['\"]|['\"]$", "");
                continue;
            }

            if (!inParamItem) continue;

            // schema: → 進入 schema 區塊
            if (trimmed.equals("schema:")) { inSchema = true; continue; }

            // parameter 欄位
            if (trimmed.startsWith("name:"))     pName = val(trimmed);
            else if (trimmed.startsWith("in:"))  pIn   = val(trimmed);
            else if (trimmed.startsWith("required:")) pRequired = "true".equals(val(trimmed));
            else if (trimmed.startsWith("type:") && pType == null) pType = val(trimmed);
            else if (trimmed.startsWith("pattern:")) pPattern = val(trimmed);
            else if (trimmed.startsWith("minimum:")) { try { pMin = Double.parseDouble(val(trimmed)); } catch (Exception e) {} }
            else if (trimmed.startsWith("maximum:")) { try { pMax = Double.parseDouble(val(trimmed)); } catch (Exception e) {} }
            else if (trimmed.startsWith("minLength:")) { try { pMinLen = Integer.parseInt(val(trimmed)); } catch (Exception e) {} }
            else if (trimmed.startsWith("maxLength:")) { try { pMaxLen = Integer.parseInt(val(trimmed)); } catch (Exception e) {} }
            else if (trimmed.startsWith("- ") && inSchema && !trimmed.startsWith("- name:") && !trimmed.startsWith("- in:")) {
                // enum 列舉值
                String enumVal = trimmed.substring(2).trim().replaceAll("^['\"]|['\"]$", "");
                if (!enumVal.isEmpty()) pEnum.add(enumVal);
            }
        }

        // 最後一組
        saveParamIfNeeded(pName, pIn, pRequired, pType, pEnum, pMin, pMax,
                pMinLen, pMaxLen, pPattern, currentParams);
        if (currentPath != null && currentMethod != null && !currentParams.isEmpty()) {
            result.put(currentMethod + " " + currentPath, currentParams);
        }

        return result;
    }

    private void saveParamIfNeeded(String name, String in, boolean required, String type,
                                   List<String> enumVals, Double min, Double max,
                                   Integer minLen, Integer maxLen, String pattern,
                                   List<ParamConstraint> list) {
        if (name != null && in != null) {
            list.add(new ParamConstraint(name, in, required, type, enumVals, min, max, minLen, maxLen, pattern));
        }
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
        // 路徑參數匹配（/api/v3/{year} vs /api/v3/2023）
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

    private int countIndent(String line) {
        int i = 0;
        while (i < line.length() && line.charAt(i) == ' ') i++;
        return i;
    }

    private String val(String trimmedLine) {
        int idx = trimmedLine.indexOf(':');
        if (idx < 0) return null;
        String v = trimmedLine.substring(idx + 1).trim();
        return v.replaceAll("^['\"]|['\"]$", "");
    }

    // JSON 解析工具
    private String jsonStr(String obj, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]+)\"").matcher(obj);
        return m.find() ? m.group(1) : null;
    }

    private Double jsonDouble(String obj, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*([\\d.\\-]+)").matcher(obj);
        if (!m.find()) return null;
        try { return Double.parseDouble(m.group(1)); } catch (Exception e) { return null; }
    }

    private Integer jsonInt(String obj, String key) {
        Double d = jsonDouble(obj, key);
        return d != null ? d.intValue() : null;
    }

    private List<String> jsonStrArray(String obj, String key) {
        List<String> result = new ArrayList<>();
        int idx = obj.indexOf("\"" + key + "\"");
        if (idx < 0) return result;
        int arrStart = obj.indexOf('[', idx);
        if (arrStart < 0) return result;
        String arr = extractBracketBlock(obj, arrStart, 500);
        Matcher m = Pattern.compile("\"([^\"]+)\"").matcher(arr);
        while (m.find()) result.add(m.group(1));
        return result;
    }

    private String extractBraceBlock(String s, int start, int maxLen) {
        int objStart = s.indexOf('{', start);
        if (objStart < 0 || objStart - start > 50) return "";
        int depth = 0, limit = Math.min(objStart + maxLen, s.length());
        StringBuilder sb = new StringBuilder();
        for (int i = objStart; i < limit; i++) {
            char c = s.charAt(i);
            if (c == '{') depth++;
            else if (c == '}') { depth--; sb.append(c); if (depth == 0) break; continue; }
            sb.append(c);
        }
        return sb.toString();
    }

    private String extractBracketBlock(String s, int start, int maxLen) {
        int arrStart = s.indexOf('[', start);
        if (arrStart < 0) return "";
        int depth = 0, limit = Math.min(arrStart + maxLen, s.length());
        StringBuilder sb = new StringBuilder();
        for (int i = arrStart; i < limit; i++) {
            char c = s.charAt(i);
            if (c == '[') depth++;
            else if (c == ']') { depth--; sb.append(c); if (depth == 0) break; continue; }
            sb.append(c);
        }
        return sb.toString();
    }

    // ════════════════════════════════════════════════════════════════════════
    // EP 策略決策（v1.1 合併自 EpStrategyDecider）
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 測試生成策略。
     *   EP_APPLICABLE    — 端點有明確參數約束，可進行等價劃分。
     *                      LLM 應同時生成正向 Outline（邊界值）+ 4xx 負向 Outline（違反約束的值）。
     *   ENUMERATION_ONLY — 端點有參數，但全部缺乏約束（bare type: string）。
     *                      LLM 只生成正向列舉 Outline（3-5 代表性值），不生成負向 Scenario。
     *   NO_PARAMS        — 固定路徑，無任何路徑或查詢參數。
     *                      LLM 生成一個正向 Scenario（非 Outline）。
     */
    public enum Strategy {
        EP_APPLICABLE, ENUMERATION_ONLY, NO_PARAMS
    }

    /** 單個端點的策略決策結果。 */
    public static class EndpointStrategy {
        public final String endpointKey;          // "GET /breed/{breed}/images"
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
     * 直接複用 parseParamsJson / parseParamsYaml 取得 Map&lt;endpoint, List&lt;ParamConstraint&gt;&gt;，
     * 再依 ParamConstraint 的約束欄位判斷策略。
     *
     * 額外處理「有路徑參數但 Swagger 未宣告 parameters 的端點」：
     *   路徑含 { → 視為 ENUMERATION_ONLY（參數存在但無約束資訊）。
     *
     * @param swaggerContent Swagger/OpenAPI JSON 或 YAML 全文
     * @return Map&lt;"METHOD /path", EndpointStrategy&gt;（依 Swagger 端點順序）
     */
    public Map<String, EndpointStrategy> decideStrategies(String swaggerContent) {
        Map<String, EndpointStrategy> result = new LinkedHashMap<>();
        if (swaggerContent == null || swaggerContent.isBlank()) return result;

        boolean isJson = swaggerContent.trim().startsWith("{");

        // 1. 取得有宣告 parameters 的端點
        Map<String, List<ParamConstraint>> endpointParams = isJson
                ? parseParamsJson(swaggerContent)
                : parseParamsYaml(swaggerContent);

        // 2. 額外取得「所有端點 key」（含 parameters 為空的端點）
        Set<String> allEndpoints = extractAllEndpointKeys(swaggerContent, isJson);

        // 3. 補入 parameters 為空的端點（以空 list 標示）
        for (String key : allEndpoints) {
            endpointParams.putIfAbsent(key, Collections.emptyList());
        }

        // 4. 對每個端點決定策略
        for (Map.Entry<String, List<ParamConstraint>> entry : endpointParams.entrySet()) {
            String endpointKey = entry.getKey();
            List<ParamConstraint> params = entry.getValue();

            // 路徑含 { 代表有路徑參數
            String[] parts = endpointKey.split(" ", 2);
            String path = parts.length > 1 ? parts[1] : "";
            boolean hasPathParam = path.contains("{") || path.contains("<");

            if (params.isEmpty() && !hasPathParam) {
                result.put(endpointKey, new EndpointStrategy(
                        endpointKey, Strategy.NO_PARAMS,
                        Collections.emptyList(), Collections.emptyList(),
                        "固定路徑，Swagger 未宣告任何路徑或查詢參數"));
                continue;
            }

            if (params.isEmpty()) {
                // 有路徑參數（從 path template 推斷）但 Swagger 未宣告約束
                result.put(endpointKey, new EndpointStrategy(
                        endpointKey, Strategy.ENUMERATION_ONLY,
                        Collections.emptyList(),
                        Collections.singletonList(path.replaceAll(".*\\{([^}]+)}.*", "$1")),
                        "路徑含參數但 Swagger 未宣告 parameters 區塊，無法進行等價劃分"));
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
        sb.append("\n【端點測試策略（依 Swagger 約束分析，必須按策略生成 Scenario）】\n\n");
        sb.append(String.format("端點總計 %d 個：等價劃分 %d 個 / 列舉覆蓋 %d 個 / 無參數 %d 個\n\n",
                strategies.size(), epCount, enumCount, noneCount));

        // Strategy A: EP_APPLICABLE
        List<EndpointStrategy> epList = strategies.values().stream()
                .filter(s -> s.strategy == Strategy.EP_APPLICABLE).collect(java.util.stream.Collectors.toList());
        if (!epList.isEmpty()) {
            sb.append("━━ 策略 A：等價劃分（有明確約束）━━\n");
            sb.append("以下端點參數有 enum / min-max / minLength-maxLength / pattern 等約束，\n");
            sb.append("必須同時生成（數量規則同前面的【每個有參數端點】規則，5 正 5 負）：\n");
            sb.append("  ✅ 正向 Scenario Outline：Examples 放 5 個合法邊界值（valid class）\n");
            sb.append("  ✅ 4xx 負向 Scenario Outline：Examples 放 5 個違反約束的值（invalid class）\n");
            sb.append("     負向斷言：Then match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus\n");
            for (EndpointStrategy s : epList) {
                sb.append(String.format("  • %s\n", s.endpointKey));
                if (!s.constrainedParams.isEmpty())
                    sb.append(String.format("    有約束參數：%s\n", String.join(", ", s.constrainedParams)));
                if (!s.unconstrainedParams.isEmpty())
                    sb.append(String.format("    無約束參數（Examples 放代表性值即可）：%s\n",
                            String.join(", ", s.unconstrainedParams)));
                sb.append(String.format("    原因：%s\n", s.rationale));
            }
            sb.append("\n");
        }

        // Strategy B: ENUMERATION_ONLY
        List<EndpointStrategy> enumList = strategies.values().stream()
                .filter(s -> s.strategy == Strategy.ENUMERATION_ONLY).collect(java.util.stream.Collectors.toList());
        if (!enumList.isEmpty()) {
            sb.append("━━ 策略 B：列舉覆蓋（無明確約束，以覆蓋率優先）━━\n");
            sb.append("以下端點的參數沒有 enum / min-max 等約束，無法用「違反約束」的方式定義無效值，\n");
            sb.append("但數量規則跟前面【每個有參數端點】規則一樣，一樣要 5 正 5 負，只是挑值方式不同：\n");
            sb.append("  ✅ 正向 Scenario Outline：Examples 放 5 個代表性正向值（真實可能存在的值）\n");
            sb.append("  ✅ 4xx 負向 Scenario Outline：Examples 放 5 個「明顯無效/不存在」的值，例如：\n");
            sb.append("     不存在的資源名稱、超長亂碼字串、含特殊符號、純數字（若預期是文字）、空白字元等，\n");
            sb.append("     用多種不同方式製造「明顯有問題的值」來湊滿 5 個，不需要知道真正的 enum 內容\n");
            sb.append("     負向斷言：Then match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus\n");
            sb.append("  ❌ 禁止生成「參數型態錯誤」這種需要知道宣告型態才能判斷的負向案例\n");
            sb.append("     （但「明顯不存在的資源」「超長字串」等通用模式可以用）\n");
            for (EndpointStrategy s : enumList) {
                sb.append(String.format("  • %s\n", s.endpointKey));
                if (!s.unconstrainedParams.isEmpty())
                    sb.append(String.format("    無約束參數：%s → 5 個代表性正向值 + 5 個明顯無效值\n",
                            String.join(", ", s.unconstrainedParams)));
                sb.append(String.format("    原因：%s\n", s.rationale));
            }
            sb.append("\n");
        }

        // Strategy C: NO_PARAMS
        List<EndpointStrategy> noParamList = strategies.values().stream()
                .filter(s -> s.strategy == Strategy.NO_PARAMS).collect(java.util.stream.Collectors.toList());
        if (!noParamList.isEmpty()) {
            sb.append("━━ 策略 C：無參數端點━━\n");
            sb.append("以下端點沒有任何路徑或查詢參數，只需一個正向 Scenario（非 Outline）：\n");
            for (EndpointStrategy s : noParamList) {
                sb.append(String.format("  • %s\n", s.endpointKey));
            }
            sb.append("\n");
        }

        sb.append("【覆蓋率原則】每個端點至少一個 Scenario，不得遺漏任何端點。\n\n");
        return sb.toString();
    }

    // ─── EP 策略輔助方法 ──────────────────────────────────────────────────

    /** 判斷 ParamConstraint 是否有任何約束（可用於等價劃分）。 */
    private boolean hasConstraint(ParamConstraint pc) {
        if (pc.enumValues != null && !pc.enumValues.isEmpty()) return true;
        if (pc.minimum  != null || pc.maximum  != null)        return true;
        if (pc.minLength != null || pc.maxLength != null)      return true;
        if (pc.pattern  != null && !pc.pattern.isEmpty())      return true;
        // required + 非純 string type → 可生成 missing required 的負向測試
        return pc.required && !"string".equals(pc.type);
    }

    // ════════════════════════════════════════════════════════════════════════
    // ✅ 新增：RL 分支判斷 —— 查詢單一參數是否有明確約束
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 回傳某個 endpoint 的「全部」參數（不管有沒有約束），
     * 供 KarateGeneratorGPT 迭代每個參數、決定要不要進 RL 分支。
     */
    public List<ParamConstraint> getAllParams(String swaggerContent, String endpointKey) {
        if (swaggerContent == null || swaggerContent.isBlank()) return new ArrayList<>();
        boolean isJson = swaggerContent.trim().startsWith("{");
        Map<String, List<ParamConstraint>> endpointParams = isJson
                ? parseParamsJson(swaggerContent)
                : parseParamsYaml(swaggerContent);
        return endpointParams.getOrDefault(endpointKey, new ArrayList<>());
    }

    /**
     * 查詢單一參數是否有 Swagger 明確約束，供 KarateGeneratorGPT 決定要不要
     * 進入 RL（ParameterValueQLearner + MutationOperators）分支：
     *   - 回傳非空 → 有約束，直接用 pickValidValue()/pickInvalidValue() 取值，不進 RL
     *   - 回傳 Optional.empty() → 無約束，才交給 RL 分支
     */
    public Optional<ParamConstraint> getParamConstraint(String swaggerContent,
                                                        String endpointKey, String paramName) {
        if (swaggerContent == null || swaggerContent.isBlank()) return Optional.empty();

        boolean isJson = swaggerContent.trim().startsWith("{");
        Map<String, List<ParamConstraint>> endpointParams = isJson
                ? parseParamsJson(swaggerContent)
                : parseParamsYaml(swaggerContent);

        List<ParamConstraint> params = endpointParams.get(endpointKey);
        if (params == null) return Optional.empty();

        for (ParamConstraint pc : params) {
            if (pc.name.equals(paramName) && hasConstraint(pc)) {
                return Optional.of(pc);
            }
        }
        return Optional.empty();
    }

    /**
     * 從有約束的 ParamConstraint 裡挑一個「合法值」，直接給 LLM 使用，
     * 不需要讓 LLM 自己猜 —— 對應設計討論裡「buildStrategyPrompt 只給參數名稱、
     * 沒給具體值」這個問題的修正。
     */
    public String pickValidValue(ParamConstraint pc) {
        if (!pc.enumValues.isEmpty())        return pc.enumValues.get(0);
        if (pc.minimum != null)              return String.valueOf(pc.minimum.intValue());
        if (pc.maximum != null)              return String.valueOf(pc.maximum.intValue());
        if (pc.minLength != null)            return "x".repeat(Math.max(1, pc.minLength));
        return "validvalue";
    }

    /** 同上，但挑一個「明確不合法」的值，用於 4xx 負向 Scenario。 */
    public String pickInvalidValue(ParamConstraint pc) {
        if (!pc.enumValues.isEmpty())        return "not_" + pc.enumValues.get(0);
        if (pc.maximum != null)              return String.valueOf(pc.maximum.intValue() + 1);
        if (pc.minimum != null)              return String.valueOf(pc.minimum.intValue() - 1);
        if (pc.maxLength != null)            return "x".repeat(pc.maxLength + 10);
        return "";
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

    /**
     * 輕量掃描 Swagger 取得「所有」端點 key（包括 parameters 為空的端點）。
     * parseParamsJson/Yaml 只收錄有 parameters 的端點，此方法補足缺口。
     */
    private Set<String> extractAllEndpointKeys(String swagger, boolean isJson) {
        Set<String> keys = new LinkedHashSet<>();
        String[] methods = {"get", "post", "put", "delete", "patch"};

        if (isJson) {
            int pathsIdx = swagger.indexOf("\"paths\"");
            if (pathsIdx < 0) return keys;
            Pattern pathPat = Pattern.compile("\"(/[a-zA-Z0-9/_{}\\-.~%+]*)\"\\s*:");
            Matcher pathM   = pathPat.matcher(swagger.substring(pathsIdx));
            while (pathM.find()) {
                String path = pathM.group(1);
                int blockStart = pathsIdx + pathM.end();
                String block   = extractBraceBlock(swagger, blockStart, 4000);
                for (String m : methods) {
                    if (Pattern.compile("\"" + m + "\"\\s*:", Pattern.CASE_INSENSITIVE)
                            .matcher(block).find()) {
                        keys.add(m.toUpperCase() + " " + path);
                    }
                }
            }
        } else {
            // YAML 行掃描
            String[] lines  = swagger.split("\\R");
            String curPath  = null;
            for (String line : lines) {
                int indent = line.length() - line.stripLeading().length();
                String t   = line.trim();
                if (indent == 2 && t.endsWith(":") && t.startsWith("/"))
                    curPath = t.substring(0, t.length() - 1);
                if (curPath != null && indent == 4 && t.endsWith(":")) {
                    String m = t.substring(0, t.length() - 1).toLowerCase();
                    for (String allowed : methods) {
                        if (allowed.equals(m))
                            keys.add(m.toUpperCase() + " " + curPath);
                    }
                }
            }
        }
        return keys;
    }
}