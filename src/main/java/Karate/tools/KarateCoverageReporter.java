package Karate.tools;

import java.util.*;
import java.util.regex.*;
import java.util.stream.Collectors;

/**
 * KarateCoverageReporter
 *
 * 分析生成的 Karate 腳本覆蓋了哪些 Swagger 端點，並在最終 log 中顯示：
 *   - Swagger 端點總數
 *   - 已覆蓋的端點數
 *   - 每個已覆蓋的端點清單（METHOD /path）
 *   - 尚未覆蓋的端點清單（若有）
 *   - 覆蓋率百分比
 *
 * 支援 JSON（OpenAPI 3.x / Swagger 2.x）與 YAML 格式的 Swagger 規格。
 */
public class KarateCoverageReporter {

    // ── 回傳值物件 ──────────────────────────────────────────────────────────

    public static class CoverageReport {
        /** Swagger 中定義的所有端點（METHOD /path），依解析順序排列 */
        public final List<String> swaggerEndpoints;
        /** Karate 腳本中有被覆蓋到的端點 */
        public final List<String> coveredEndpoints;
        /** Karate 腳本中尚未覆蓋的端點 */
        public final List<String> missingEndpoints;

        public CoverageReport(List<String> swaggerEndpoints,
                              List<String> coveredEndpoints,
                              List<String> missingEndpoints) {
            this.swaggerEndpoints = Collections.unmodifiableList(swaggerEndpoints);
            this.coveredEndpoints  = Collections.unmodifiableList(coveredEndpoints);
            this.missingEndpoints  = Collections.unmodifiableList(missingEndpoints);
        }

        public int totalCount()    { return swaggerEndpoints.size(); }
        public int coveredCount()  { return coveredEndpoints.size(); }
        public int missingCount()  { return missingEndpoints.size(); }

        public double coveragePercentage() {
            if (totalCount() == 0) return 0.0;
            return (coveredCount() * 100.0) / totalCount();
        }
    }

    // ── 主要分析方法 ────────────────────────────────────────────────────────

    /**
     * 執行覆蓋率分析並將結果直接印出至 stdout。
     *
     * @param karateScript  最終生成的 Karate feature 腳本內容
     * @param swaggerContent Swagger / OpenAPI 規格內容（JSON 或 YAML）
     * @return CoverageReport 物件，呼叫端可再自行使用
     */
    public CoverageReport analyzeAndPrint(String karateScript, String swaggerContent) {
        CoverageReport report = analyze(karateScript, swaggerContent);
        printReport(report);
        return report;
    }

    /**
     * 純分析，不印出任何 log。
     */
    public CoverageReport analyze(String karateScript, String swaggerContent) {
        List<String> swaggerEndpoints = extractSwaggerEndpoints(swaggerContent);
        List<String> covered  = new ArrayList<>();
        List<String> missing  = new ArrayList<>();

        for (String ep : swaggerEndpoints) {
            if (isEndpointCovered(karateScript, ep)) {
                covered.add(ep);
            } else {
                missing.add(ep);
            }
        }

        return new CoverageReport(swaggerEndpoints, covered, missing);
    }

    // ── 印出報告 ────────────────────────────────────────────────────────────

    private void printReport(CoverageReport report) {
        String bar = "═".repeat(80);
        System.out.println("\n" + bar);
        System.out.println("【步驟 14】Karate 腳本端點覆蓋率分析");
        System.out.println(bar);

        if (report.totalCount() == 0) {
            System.out.println("  ⚠  無法從 Swagger 解析端點清單，跳過覆蓋率分析");
            System.out.println(bar);
            return;
        }

        // ── 統計摘要 ──────────────────────────────────────────────────────
        System.out.printf("  Swagger 端點總數  ：%d%n", report.totalCount());
        System.out.printf("  已覆蓋端點數      ：%d%n", report.coveredCount());
        System.out.printf("  未覆蓋端點數      ：%d%n", report.missingCount());
        System.out.printf("  覆蓋率            ：%.1f%%%n", report.coveragePercentage());

        // ── 已覆蓋端點清單 ────────────────────────────────────────────────
        System.out.println();
        System.out.println("  ✅ 已覆蓋的端點：");
        if (report.coveredEndpoints.isEmpty()) {
            System.out.println("      （無）");
        } else {
            for (String ep : report.coveredEndpoints) {
                System.out.println("      ✔  " + ep);
            }
        }

        // ── 未覆蓋端點清單 ────────────────────────────────────────────────
        if (!report.missingEndpoints.isEmpty()) {
            System.out.println();
            System.out.println("  ❌ 尚未覆蓋的端點：");
            for (String ep : report.missingEndpoints) {
                System.out.println("      ✘  " + ep);
            }
        }

        // ── 覆蓋率評級 ────────────────────────────────────────────────────
        System.out.println();
        double pct = report.coveragePercentage();
        String grade;
        if      (pct >= 100.0) grade = "🏆 完整覆蓋（100%）";
        else if (pct >=  80.0) grade = "✅ 覆蓋率良好（≥80%）";
        else if (pct >=  50.0) grade = "⚠  覆蓋率偏低（50%~80%），建議補充測試";
        else                   grade = "❗ 覆蓋率不足（<50%），請確認腳本完整性";
        System.out.println("  " + grade);
        System.out.println(bar);
    }

    // ── 從 Swagger 萃取端點清單（METHOD /path） ─────────────────────────────

    /**
     * 支援 JSON（OpenAPI 3.x / Swagger 2.x）與 YAML 格式。
     * 回傳格式：["GET /pets", "POST /pets", "GET /pets/{id}", ...]
     */
    List<String> extractSwaggerEndpoints(String swaggerContent) {
        if (swaggerContent == null || swaggerContent.isEmpty()) return Collections.emptyList();

        List<String> endpoints = new ArrayList<>();
        Set<String>  seen      = new LinkedHashSet<>();

        String trimmed = swaggerContent.trim();

        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            // ── JSON 格式 ──────────────────────────────────────────────────
            extractFromJson(swaggerContent, seen, endpoints);
        } else {
            // ── YAML 格式 ──────────────────────────────────────────────────
            extractFromYaml(swaggerContent, seen, endpoints);
        }

        // 備用：若以上兩種都解不到，用寬鬆 regex 再試一次
        if (endpoints.isEmpty()) {
            extractFallback(swaggerContent, seen, endpoints);
        }

        return endpoints;
    }

    private void extractFromJson(String swagger, Set<String> seen, List<String> result) {
        // 找到 "paths" 物件，再逐一解析 path key 和 HTTP method key
        int pathsIdx = swagger.indexOf("\"paths\"");
        if (pathsIdx < 0) return;

        int braceStart = swagger.indexOf('{', pathsIdx + 7);
        if (braceStart < 0) return;

        // 找到 paths 物件的結尾大括號
        int braceEnd = findMatchingBrace(swagger, braceStart);
        if (braceEnd < 0) braceEnd = Math.min(braceStart + 60000, swagger.length() - 1);

        String pathsBlock = swagger.substring(braceStart, braceEnd + 1);

        // 解析每個 path key，然後找其下的 HTTP method key
        // 策略：逐一找 "/<path>" : { 然後在其內部找 "get"/"post"/... :
        Pattern pathKeyPat = Pattern.compile("\"(/[^\"]+)\"\\s*:\\s*\\{", Pattern.DOTALL);
        Matcher pathMatcher = pathKeyPat.matcher(pathsBlock);

        while (pathMatcher.find()) {
            String path = pathMatcher.group(1);
            if (!path.startsWith("/") || path.contains("://")) continue;

            // 找此 path 物件的內容範圍
            int pathObjStart = pathMatcher.end() - 1; // 指向 '{'
            int pathObjEnd   = findMatchingBrace(pathsBlock, pathObjStart);
            if (pathObjEnd < 0) pathObjEnd = Math.min(pathObjStart + 5000, pathsBlock.length() - 1);

            String pathObj = pathsBlock.substring(pathObjStart, pathObjEnd + 1);

            // 在 path 物件內找 HTTP method
            for (String method : new String[]{"get", "post", "put", "delete", "patch", "head", "options"}) {
                // 比對 "get": { 或 "GET": {
                Pattern methodPat = Pattern.compile(
                        "\"(" + method + ")\"\\s*:\\s*\\{",
                        Pattern.CASE_INSENSITIVE);
                if (methodPat.matcher(pathObj).find()) {
                    String ep = method.toUpperCase() + " " + path;
                    if (seen.add(ep)) result.add(ep);
                }
            }
        }
    }

    private void extractFromYaml(String swagger, Set<String> seen, List<String> result) {
        String[] lines = swagger.split("\n");
        boolean inPaths   = false;
        String  curPath   = null;
        int     pathIndent = -1;

        for (String line : lines) {
            String trimLine = line.trim();
            if (trimLine.isEmpty() || trimLine.startsWith("#")) continue;

            // 偵測 paths: 區塊開始
            if (trimLine.equals("paths:") || trimLine.startsWith("paths:")) {
                inPaths   = true;
                pathIndent = -1;
                curPath   = null;
                continue;
            }

            if (!inPaths) continue;

            // 離開 paths 區塊（頂層非縮排的 key，如 components:、info: 等）
            if (!trimLine.startsWith("#") && !trimLine.isEmpty()) {
                int indent = leadingSpaces(line);
                if (indent == 0 && !trimLine.startsWith("/")) {
                    inPaths = false;
                    continue;
                }
            }

            // 偵測 path key（/xxx:）
            Matcher pathM = Pattern.compile("^(\\s+)(/[^:\\s]+)\\s*:").matcher(line);
            if (pathM.find()) {
                int indent = pathM.group(1).length();
                if (pathIndent < 0) pathIndent = indent;   // 第一個路徑決定縮排基準
                if (indent <= pathIndent + 1) {
                    curPath = pathM.group(2);
                    continue;
                }
            }

            // 偵測 HTTP method key（get:, post: 等）
            if (curPath != null) {
                Matcher methodM = Pattern.compile(
                        "^\\s+(get|post|put|delete|patch|head|options)\\s*:",
                        Pattern.CASE_INSENSITIVE).matcher(line);
                if (methodM.find()) {
                    String ep = methodM.group(1).toUpperCase() + " " + curPath;
                    if (seen.add(ep)) result.add(ep);
                }
            }
        }
    }

    /** 最後備用：寬鬆 regex，掃描整個文件中類似 "get":{} 在路徑 key 後面的組合 */
    private void extractFallback(String swagger, Set<String> seen, List<String> result) {
        Pattern pat = Pattern.compile(
                "\"(/[^\"]+)\"[^}]*\"(get|post|put|delete|patch)\"",
                Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
        Matcher m = pat.matcher(swagger);
        while (m.find()) {
            String path   = m.group(1);
            String method = m.group(2).toUpperCase();
            if (!path.startsWith("/") || path.contains("://")) continue;
            String ep = method + " " + path;
            if (seen.add(ep)) result.add(ep);
        }
    }

    // ── 判斷端點是否出現在 Karate 腳本中 ──────────────────────────────────

    /**
     * 比對規則（由寬到嚴，任一通過即視為已覆蓋）：
     *   1. 腳本中 Given path '...' 含有 path 的靜態部分（去掉 {param}）
     *   2. 路徑正規化後（{param} → [^/]+）以 regex 比對腳本
     */
    boolean isEndpointCovered(String script, String endpoint) {
        if (script == null || script.isEmpty()) return false;
        if (endpoint == null || endpoint.isEmpty()) return false;

        // 分離 METHOD 和 /path
        String pathPart = endpoint.contains(" ")
                ? endpoint.substring(endpoint.indexOf(' ') + 1)
                : endpoint;

        // ── 靜態部分：去掉 {param} 後的路徑核心 ──────────────────────────
        String staticPart = pathPart.replaceAll("\\{[^}]+\\}", "").replaceAll("//+", "/");

        // 同時準備「有尾斜線」與「無尾斜線」兩個版本，任一比中即算覆蓋
        String staticNoSlash = (staticPart.endsWith("/") && staticPart.length() > 1)
                ? staticPart.substring(0, staticPart.length() - 1)
                : staticPart;
        String staticWithSlash = staticNoSlash + "/";

        // ── 規則 1a：無尾斜線版本 ────────────────────────────────────────
        if (!staticNoSlash.isEmpty() && script.contains(staticNoSlash)) {
            return true;
        }
        // ── 規則 1b：有尾斜線版本（針對 /everything/ 這類路徑）──────────
        if (script.contains(staticWithSlash)) {
            return true;
        }

        // ── 規則 2：正規化後 regex 比對（支援 {param} 參數化路徑）──────────
        try {
            String regexPath = Pattern.quote(pathPart)
                    .replaceAll("\\\\\\{[^}]+\\\\\\}", "[^/'\"<>]+");
            if (Pattern.compile(regexPath, Pattern.CASE_INSENSITIVE).matcher(script).find()) {
                return true;
            }
            // 尾斜線容錯版本
            String regexNoSlash = Pattern.quote(staticNoSlash);
            if (Pattern.compile(regexNoSlash + "/?", Pattern.CASE_INSENSITIVE).matcher(script).find()) {
                return true;
            }
        } catch (PatternSyntaxException ignored) {}

        // ── 規則 3：Karate 路徑佔位符形式 <param> ─────────────────────────
        String karatePath = pathPart.replaceAll("\\{([^}]+)\\}", "<$1>");
        if (script.contains(karatePath)) {
            return true;
        }
        String karateNoSlash = (karatePath.endsWith("/") && karatePath.length() > 1)
                ? karatePath.substring(0, karatePath.length() - 1) : karatePath;
        if (script.contains(karateNoSlash)) {
            return true;
        }

        return false;
    }

    // ── 工具方法 ────────────────────────────────────────────────────────────

    /** 找到對應 '{' 的 '}' 索引（支援巢狀） */
    private int findMatchingBrace(String s, int openIdx) {
        int depth = 0;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    /** 計算字串開頭的空格數 */
    private int leadingSpaces(String line) {
        int count = 0;
        for (char c : line.toCharArray()) {
            if (c == ' ')       count++;
            else if (c == '\t') count += 2;
            else break;
        }
        return count;
    }
}