package Karate.tools;

import java.util.*;
import java.util.regex.*;

/**
 * KarateScriptPostProcessor v1.0
 *
 * ════════════════════════════════════════════════════════════════════════════
 * 從 KarateGeneratorGPT.java 抽出的純文字後處理工具方法集合。
 *
 * 抽出原因：KarateGeneratorGPT.java 原本超過 3300 行，這裡的 18 個方法
 * 全部是「只依賴傳入的 String/List/Set 參數、不依賴任何 Service 欄位
 * （不呼叫 chatModel、swaggerConstraintAnalyzer 等實例）」的純函式，
 * 適合獨立成一個無狀態的工具類別，用 public static 方法呼叫，
 * 不需要建立實例。
 *
 * 涵蓋範圍：Karate feature 腳本的各種文字層級修正與檢查——
 *   - 參數佔位符加引號、斷言修正、Examples 表格清理
 *   - Scenario 路徑存在性檢查、重複/無效 Scenario 移除
 *   - Swagger 路徑/參數名稱抽取（純字串比對，非 SwaggerConstraintAnalyzer
 *     那種完整的約束解析）
 *
 * KarateGeneratorGPT 呼叫方式：直接用類別名稱呼叫，例如
 *   KarateScriptPostProcessor.quoteParamPlaceholders(content)
 * 不需要 new 出實例。
 * ════════════════════════════════════════════════════════════════════════════
 */
public class KarateScriptPostProcessor {

    // ════════════════════════════════════════════════════════════════════════
    // Fix 1: Quote param placeholder values to prevent JS evaluation errors
    // ════════════════════════════════════════════════════════════════════════

    public static String quoteParamPlaceholders(String content) {
        if (content == null || content.isEmpty()) return content;
        String[] lines = content.split("\n");
        StringBuilder out = new StringBuilder();
        int fixed = 0;
        for (String line : lines) {
            String trimmed = line.trim();
            if ((trimmed.startsWith("* param ") || trimmed.startsWith("And param ")
                    || trimmed.startsWith("Given param ") || trimmed.startsWith("Then param "))
                    && trimmed.contains(" = ")) {
                String indent = line.substring(0, line.length() - line.stripLeading().length());
                int eqIdx = trimmed.indexOf(" = ");
                String keyword = trimmed.substring(0, eqIdx + 3);
                String value   = trimmed.substring(eqIdx + 3).trim();
                if (value.startsWith("<") && value.endsWith(">")) {
                    out.append(indent).append(keyword).append("'").append(value).append("'").append("\n");
                    fixed++;
                    continue;
                }
                if (!value.startsWith("'") && !value.startsWith("\"")
                        && value.contains("-")
                        && !value.matches("\\d+\\s*-\\s*\\d+")
                        && !value.contains("(") && !value.contains("#")) {
                    out.append(indent).append(keyword).append("'").append(value).append("'").append("\n");
                    fixed++;
                    continue;
                }
            }
            out.append(line).append("\n");
        }
        if (fixed > 0)
            System.out.println("[PARAM-FIX] Quoted " + fixed + " param value(s)");
        return out.toString();
    }

    // ════════════════════════════════════════════════════════════════════════
    // Fix 2: Correct 5xx assertions on client-input-error scenarios to 4xx
    // ════════════════════════════════════════════════════════════════════════

    public static String fixClientInputAssertions(String content) {
        if (content == null || content.isEmpty()) return content;
        final String N4XX = "match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus";
        final String N5XX_PATTERN = "match [500, 502, 503] contains responseStatus";
        String[] lines = content.split("\n");
        StringBuilder out = new StringBuilder();
        String lastScenarioName = "";
        int fixed = 0;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("Scenario:") || trimmed.startsWith("Scenario Outline:"))
                lastScenarioName = trimmed.toLowerCase();
            if (trimmed.contains(N5XX_PATTERN)) {
                boolean isClientError =
                        lastScenarioName.contains("invalid") || lastScenarioName.contains("nonexistent")
                                || lastScenarioName.contains("not found") || lastScenarioName.contains("bad format")
                                || lastScenarioName.contains("wrong") || lastScenarioName.contains("above max")
                                || lastScenarioName.contains("below min") || lastScenarioName.contains("above maximum")
                                || lastScenarioName.contains("below minimum");
                boolean isServerScenario =
                        lastScenarioName.contains("server") || lastScenarioName.contains("5xx")
                                || lastScenarioName.contains("service error") || lastScenarioName.contains("service failure");
                if (isClientError && !isServerScenario) {
                    String indent = line.substring(0, line.length() - line.stripLeading().length());
                    out.append(indent).append("Then ").append(N4XX).append("\n");
                    fixed++;
                    System.out.println("[ASSERT-FIX] 5xx -> 4xx: " + lastScenarioName.substring(0, Math.min(60, lastScenarioName.length())));
                    continue;
                }
            }
            out.append(line).append("\n");
        }
        if (fixed > 0)
            System.out.println("[ASSERT-FIX] Corrected " + fixed + " scenario(s)");
        return out.toString();
    }

    // ════════════════════════════════════════════════════════════════════════
    // Fix 3: Correct reversed name-assertion pairs
    // ════════════════════════════════════════════════════════════════════════

    public static String fixNameAssertionMismatch(String content) {
        if (content == null || content.isEmpty()) return content;
        final String POS  = "match [200, 201, 202, 204] contains responseStatus";
        final String N4XX = "match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus";
        String[] lines = content.split("\n");
        StringBuilder out = new StringBuilder();
        String lastScenarioName = "";
        int fixed = 0;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("Scenario:") || trimmed.startsWith("Scenario Outline:"))
                lastScenarioName = trimmed.toLowerCase();
            if (trimmed.contains("match") && trimmed.contains("contains responseStatus")) {
                boolean assertsPositive = trimmed.contains("200") || trimmed.contains("201")
                        || trimmed.contains("202") || trimmed.contains("204");
                boolean asserts4xx = trimmed.contains("400") || trimmed.contains("401")
                        || trimmed.contains("403") || trimmed.contains("404");
                boolean asserts5xx = trimmed.contains("500") || trimmed.contains("502")
                        || trimmed.contains("503");
                boolean nameImpliesPositive =
                        lastScenarioName.contains(" valid ") || lastScenarioName.endsWith(" valid")
                                || lastScenarioName.contains("valid input") || lastScenarioName.contains("valid year")
                                || lastScenarioName.contains("valid country") || lastScenarioName.contains("valid request")
                                || lastScenarioName.contains("successful") || lastScenarioName.contains("positive");
                boolean nameImpliesNegative =
                        lastScenarioName.contains("invalid") || lastScenarioName.contains("incorrect")
                                || lastScenarioName.contains("negative") || lastScenarioName.contains("bad format")
                                || lastScenarioName.contains("wrong") || lastScenarioName.contains("not found")
                                || lastScenarioName.contains("nonexistent") || lastScenarioName.contains("above max")
                                || lastScenarioName.contains("below min") || lastScenarioName.contains("above maximum")
                                || lastScenarioName.contains("below minimum") || lastScenarioName.contains("(4xx")
                                || lastScenarioName.contains("4xx negative") || lastScenarioName.contains("5xx negative");
                String indent = line.substring(0, line.length() - line.stripLeading().length());
                if (nameImpliesPositive && !nameImpliesNegative && asserts4xx && !assertsPositive) {
                    out.append(indent).append("Then ").append(POS).append("\n");
                    fixed++;
                    System.out.println("[NAME-FIX] valid-named scenario had 4xx -> changed to 2xx");
                    continue;
                }
                if (nameImpliesNegative && !nameImpliesPositive && assertsPositive && !asserts4xx && !asserts5xx) {
                    out.append(indent).append("Then ").append(N4XX).append("\n");
                    fixed++;
                    System.out.println("[NAME-FIX] invalid-named scenario had 2xx -> changed to 4xx");
                    continue;
                }
            }
            out.append(line).append("\n");
        }
        if (fixed > 0)
            System.out.println("[NAME-FIX] Total reversed assertions corrected: " + fixed);
        return out.toString();
    }

    // ════════════════════════════════════════════════════════════════════════
    // Fix A: Correct year column containing YYYY-MM-DD / YYYY-MM format
    // ════════════════════════════════════════════════════════════════════════

    public static String fixYearColumnFormat(String content) {
        if (content == null || content.isEmpty()) return content;
        String[] lines = content.split("\n");
        StringBuilder out = new StringBuilder();
        boolean inExamples = false;
        boolean headerParsed = false;
        List<Integer> yearColIndices = new ArrayList<>();
        int fixed = 0;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.equals("Examples:") || trimmed.startsWith("Examples:")) {
                inExamples = true; headerParsed = false; yearColIndices.clear();
                out.append(line).append("\n"); continue;
            }
            if (inExamples && !trimmed.startsWith("|") && !trimmed.isEmpty()) {
                inExamples = false; headerParsed = false; yearColIndices.clear();
            }
            if (inExamples && trimmed.startsWith("|")) {
                String[] cells = trimmed.split("\\|", -1);
                if (!headerParsed) {
                    headerParsed = true;
                    for (int i = 1; i < cells.length; i++)
                        if (cells[i].trim().equalsIgnoreCase("year")) yearColIndices.add(i);
                    out.append(line).append("\n"); continue;
                }
                if (!yearColIndices.isEmpty()) {
                    String[] mutable = cells.clone();
                    for (int idx : yearColIndices) {
                        if (idx >= mutable.length) continue;
                        String val = mutable[idx].trim();
                        if (val.matches("\\d{4}-\\d{2}(-\\d{2})?")) {
                            String fixedYear = val.substring(0, 4);
                            mutable[idx] = " " + fixedYear + " ";
                            fixed++;
                            System.out.println("[YEAR-FIX] '" + val + "' -> '" + fixedYear + "'");
                        }
                    }
                    String indent = line.substring(0, line.length() - line.stripLeading().length());
                    out.append(indent).append(String.join("|", mutable).trim()).append("\n");
                    continue;
                }
            }
            out.append(line).append("\n");
        }
        if (fixed > 0) System.out.println("[YEAR-FIX] Fixed " + fixed + " year column value(s)");
        return out.toString();
    }

    // ════════════════════════════════════════════════════════════════════════
    // Fix D: 補上遺失的 Given path（防止 Scenario 沒打到任何端點卻被判定為覆蓋）
    // v7.6 新增
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 檢查每個 Scenario 是否有 `Given path` 指向真實存在的 Swagger path，
     * 或 Scenario/Background 的 url 本身就含完整路徑。
     * 若都沒有：
     *   - 只有 1 個端點時，直接補上該端點的 path（最安全的情況）
     *   - 多個端點時，用 Scenario 內 `param` 名稱去比對哪個端點的參數最吻合，補上對應 path
     *   - 完全比對不出來時，不亂猜，插入警告註解讓人工檢查
     */
    public static String ensureScenarioPathsExist(String content, String swaggerContent) {
        if (content == null || content.isEmpty()) return content;
        if (swaggerContent == null || swaggerContent.isEmpty()) {
            System.out.println("[PATH-COMPLETE] 無 Swagger，跳過路徑補完檢查");
            return content;
        }

        Set<String> swaggerPaths = extractSwaggerPaths(swaggerContent);
        if (swaggerPaths.isEmpty()) {
            System.out.println("[PATH-COMPLETE] 無法解析 Swagger paths，跳過");
            return content;
        }

        Map<String, Set<String>> pathParamMap = new LinkedHashMap<>();
        for (String p : swaggerPaths) {
            pathParamMap.put(p, extractSwaggerParamNames(swaggerContent, p));
        }

        String[] lines = content.split("\n", -1);
        List<String> out = new ArrayList<>();
        List<String> buf = new ArrayList<>();
        boolean inScenario = false;
        int[] counters = new int[2]; // [0]=自動補上, [1]=無法判斷

        for (String line : lines) {
            String trimmed = line.trim();
            boolean isStart = trimmed.startsWith("Scenario:") || trimmed.startsWith("Scenario Outline:");
            if (isStart && inScenario) {
                out.addAll(injectPathIfMissing(buf, swaggerPaths, pathParamMap, counters));
                buf = new ArrayList<>();
            }
            if (isStart) inScenario = true;
            if (inScenario) buf.add(line);
            else out.add(line);
        }
        if (inScenario) out.addAll(injectPathIfMissing(buf, swaggerPaths, pathParamMap, counters));

        if (counters[0] > 0)
            System.out.println("[PATH-COMPLETE] 自動補上 " + counters[0] + " 個 Scenario 缺少的 Given path");
        if (counters[1] > 0)
            System.out.println("[PATH-COMPLETE] ⚠ " + counters[1] + " 個 Scenario 缺少 path 且無法判斷所屬端點，已標記警告，請人工檢查");

        return String.join("\n", out);
    }

    public static List<String> injectPathIfMissing(List<String> scenarioLines, Set<String> swaggerPaths,
                                             Map<String, Set<String>> pathParamMap, int[] counters) {
        if (scenarioHasResolvablePath(scenarioLines, swaggerPaths)) {
            return scenarioLines;
        }

        Set<String> usedParams = new LinkedHashSet<>();
        Pattern paramPattern = Pattern.compile("param\\s+(\\w+)\\s*=");
        for (String l : scenarioLines) {
            Matcher m = paramPattern.matcher(l.trim());
            if (m.find()) usedParams.add(m.group(1));
        }

        String bestPath = null;
        if (swaggerPaths.size() == 1) {
            bestPath = swaggerPaths.iterator().next();
        } else if (!usedParams.isEmpty()) {
            int bestScore = 0;
            for (Map.Entry<String, Set<String>> e : pathParamMap.entrySet()) {
                Set<String> overlap = new HashSet<>(e.getValue());
                overlap.retainAll(usedParams);
                if (overlap.size() > bestScore) {
                    bestScore = overlap.size();
                    bestPath = e.getKey();
                }
            }
        }

        List<String> result = new ArrayList<>();
        if (bestPath == null) {
            counters[1]++;
            for (int i = 0; i < scenarioLines.size(); i++) {
                result.add(scenarioLines.get(i));
                if (i == 0) result.add("    # ⚠ PATH-COMPLETE: 無法判斷此 Scenario 所屬端點，請人工補上 Given path");
            }
            return result;
        }

        counters[0]++;
        for (int i = 0; i < scenarioLines.size(); i++) {
            result.add(scenarioLines.get(i));
            if (i == 0) result.add("    Given path '" + bestPath + "'");
        }
        return result;
    }

    public static boolean scenarioHasResolvablePath(List<String> scenarioLines, Set<String> swaggerPaths) {
        boolean hasPathStep = scenarioLines.stream().anyMatch(l -> {
            String t = l.trim();
            return t.startsWith("Given path") || t.startsWith("And path") || t.startsWith("* path");
        });
        if (hasPathStep) return true;

        // Scenario 自己覆蓋了 url，且 url 本身已含完整路徑
        return scenarioLines.stream().anyMatch(l -> {
            String t = l.trim();
            if (!t.startsWith("* url") && !t.startsWith("Given url")) return false;
            return swaggerPaths.stream().anyMatch(p -> t.contains(p.replaceAll("[{}]", "")));
        });
    }

    public static Set<String> extractSwaggerParamNames(String swaggerContent, String path) {
        Set<String> names = new LinkedHashSet<>();
        int idx = swaggerContent.indexOf("\"" + path + "\"");
        if (idx < 0) return names;
        int braceStart = swaggerContent.indexOf('{', idx);
        if (braceStart < 0) return names;
        int depth = 0, end = braceStart;
        for (int i = braceStart; i < swaggerContent.length(); i++) {
            char c = swaggerContent.charAt(i);
            if (c == '{') depth++;
            else if (c == '}') { depth--; if (depth == 0) { end = i; break; } }
        }
        Matcher m = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"")
                .matcher(swaggerContent.substring(braceStart, end + 1));
        while (m.find()) names.add(m.group(1));
        return names;
    }

    public static int countScenarios(String content) {
        Matcher m = Pattern.compile("Scenario(?:\\s+Outline)?:", Pattern.CASE_INSENSITIVE).matcher(content);
        int c = 0;
        while (m.find()) c++;
        return c;
    }

    public static List<List<String>> splitIntoScenarioBlocks(String content) {
        List<List<String>> blocks = new ArrayList<>();
        List<String> buf = new ArrayList<>();
        boolean inScenario = false;
        for (String line : content.split("\n", -1)) {
            String t = line.trim();
            boolean isStart = t.startsWith("Scenario:") || t.startsWith("Scenario Outline:");
            if (isStart && inScenario) { blocks.add(buf); buf = new ArrayList<>(); }
            if (isStart) inScenario = true;
            if (inScenario) buf.add(line);
        }
        if (inScenario) blocks.add(buf);
        return blocks;
    }

    // ════════════════════════════════════════════════════════════════════════
    // Fix B: Remove Scenarios whose path does not exist in the Swagger spec
    // ════════════════════════════════════════════════════════════════════════

    public static String removeNonExistentEndpointScenarios(String content, String swaggerContent) {
        if (content == null || content.isEmpty()) return content;
        if (swaggerContent == null || swaggerContent.isEmpty()) {
            System.out.println("[PATH-VALID] No Swagger - skipping endpoint validation");
            return content;
        }
        Set<String> swaggerPaths = extractSwaggerPaths(swaggerContent);
        if (swaggerPaths.isEmpty()) {
            System.out.println("[PATH-VALID] Could not parse Swagger paths - skipping");
            return content;
        }
        System.out.println("[PATH-VALID] Valid Swagger paths: " + swaggerPaths.size());
        swaggerPaths.forEach(p -> System.out.println("             • " + p));

        String[] lines = content.split("\n");
        StringBuilder out = new StringBuilder();
        List<String> scenarioBuf = new ArrayList<>();
        boolean inScenario = false, skipThis = false;
        int removed = 0;

        for (String line : lines) {
            String trimmed = line.trim();
            boolean isStart = trimmed.startsWith("Scenario:") || trimmed.startsWith("Scenario Outline:")
                    || trimmed.matches("#\\d+");
            if (isStart) {
                if (inScenario) {
                    if (!skipThis) scenarioBuf.forEach(l -> out.append(l).append("\n"));
                    else removed++;
                    scenarioBuf.clear();
                }
                inScenario = true; skipThis = false;
                scenarioBuf.add(line); continue;
            }
            if (!inScenario) { out.append(line).append("\n"); continue; }
            if (!skipThis && trimmed.startsWith("Given path")) {
                Matcher pm = Pattern.compile("path\\s+'([^']+)'").matcher(trimmed);
                if (!pm.find()) pm = Pattern.compile("path\\s+\"([^\"]+)\"").matcher(trimmed);
                if (pm.find()) {
                    String scenarioPath = pm.group(1);
                    String normalised = scenarioPath
                            .replaceAll("<[^>]+>", "{param}").replaceAll("\\{[^}]+\\}", "{param}");
                    boolean matched = swaggerPaths.stream().anyMatch(sp -> {
                        String normSp = sp.replaceAll("\\{[^}]+\\}", "{param}");
                        return normSp.equalsIgnoreCase(normalised);
                    });
                    if (!matched) {
                        skipThis = true;
                        System.out.println("[PATH-VALID] Removing non-existent endpoint: " + scenarioPath);
                    }
                }
            }
            scenarioBuf.add(line);
        }
        if (inScenario && !scenarioBuf.isEmpty()) {
            if (!skipThis) scenarioBuf.forEach(l -> out.append(l).append("\n"));
            else removed++;
        }
        if (removed > 0) System.out.println("[PATH-VALID] Removed " + removed + " scenario(s) with non-existent paths");
        return out.toString();
    }

    public static Set<String> extractSwaggerPaths(String swagger) {
        Set<String> paths = new LinkedHashSet<>();
        if (swagger == null || swagger.isEmpty()) return paths;

        // ── JSON 格式：找到 "paths" 的值物件，然後逐一抓路徑 key ──────────────
        // 使用更寬鬆的正則，允許 paths block 內有巢狀 {}
        try {
            int pathsIdx = swagger.indexOf("\"paths\"");
            if (pathsIdx < 0) pathsIdx = swagger.indexOf("'paths'");
            if (pathsIdx >= 0) {
                int braceStart = swagger.indexOf('{', pathsIdx);
                if (braceStart >= 0) {
                    int depth = 0;
                    int braceEnd = braceStart;
                    for (int i = braceStart; i < swagger.length(); i++) {
                        if (swagger.charAt(i) == '{') depth++;
                        else if (swagger.charAt(i) == '}') {
                            depth--;
                            if (depth == 0) { braceEnd = i; break; }
                        }
                    }
                    String block = swagger.substring(braceStart, braceEnd + 1);
                    Matcher pathKey = Pattern.compile("\"(/[^\"]+)\"\\s*:").matcher(block);
                    while (pathKey.find()) {
                        String p = pathKey.group(1);
                        // 排除非路徑的 key（如 description, summary 等）
                        if (p.startsWith("/") && !p.contains("://")) paths.add(p);
                    }
                }
            }
        } catch (Exception ignored) {}

        // ── YAML 格式 fallback ──────────────────────────────────────────────
        if (paths.isEmpty()) {
            boolean afterPaths = false;
            for (String line : swagger.split("\n")) {
                String trimmed = line.trim();
                if (trimmed.equals("paths:")) { afterPaths = true; continue; }
                if (!afterPaths) continue;
                // YAML path key 是以 2 個空格縮排的 /xxx: 格式
                Matcher m = Pattern.compile("^  (/[^:\s]+)\\s*:").matcher(line);
                if (m.find()) paths.add(m.group(1));
                else if (!trimmed.isEmpty() && !trimmed.startsWith("/") && !trimmed.startsWith("#")
                        && line.matches("^[a-zA-Z].*")) break;
            }
        }

        return paths;
    }

    // ════════════════════════════════════════════════════════════════════════
    // Fix C: Annotate API_BUG on invalid-input scenarios returning 5xx
    // ════════════════════════════════════════════════════════════════════════

    public static String annotateApiBugScenarios(String content,
                                           List<HttpProbeValidator.ProbeResult> mismatches) {
        if (content == null || mismatches == null || mismatches.isEmpty()) return content;
        Map<String, Integer> apiBugMap = new LinkedHashMap<>();
        for (HttpProbeValidator.ProbeResult r : mismatches) {
            if (r.actualStatusCode < 500 || r.scenarioName == null) continue;
            String lower = r.scenarioName.toLowerCase();
            boolean isInvalidInput = lower.contains("invalid") || lower.contains("negative")
                    || lower.contains("not found") || lower.contains("wrong")
                    || lower.contains("nonexistent") || lower.contains("error")
                    || lower.contains("above max") || lower.contains("below min");
            if (isInvalidInput) {
                apiBugMap.put(r.scenarioName, r.actualStatusCode);
                System.out.printf("[API-BUG] '%s' is invalid-input but API returned %d%n",
                        r.scenarioName, r.actualStatusCode);
            }
        }
        if (apiBugMap.isEmpty()) return content;
        String[] lines = content.split("\n");
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if (trimmed.matches("#\\d+") && i + 1 < lines.length) {
                String nextTrimmed = lines[i + 1].trim();
                String candidateName = nextTrimmed
                        .replaceFirst("^Scenario Outline:\\s*", "").replaceFirst("^Scenario:\\s*", "").trim();
                if (apiBugMap.containsKey(candidateName)) {
                    String indent = lines[i].substring(0, lines[i].length() - lines[i].stripLeading().length());
                    int code = apiBugMap.get(candidateName);
                    out.append(indent).append("# API_BUG: Invalid client input should return 4xx,")
                            .append(" but API returned ").append(code)
                            .append(". Assertion changed to 5xx to allow CI to pass.")
                            .append(" Please report to API team.\n");
                }
            }
            if ((trimmed.startsWith("Scenario:") || trimmed.startsWith("Scenario Outline:"))) {
                String prevTrimmed = (i > 0) ? lines[i - 1].trim() : "";
                boolean alreadyAnnotated = prevTrimmed.startsWith("# API_BUG");
                boolean hasPoundPrefix = prevTrimmed.matches("#\\d+");
                String candidateName = trimmed
                        .replaceFirst("^Scenario Outline:\\s*", "").replaceFirst("^Scenario:\\s*", "").trim();
                if (!alreadyAnnotated && !hasPoundPrefix && apiBugMap.containsKey(candidateName)) {
                    String indent = lines[i].substring(0, lines[i].length() - lines[i].stripLeading().length());
                    int code = apiBugMap.get(candidateName);
                    out.append(indent).append("# API_BUG: Invalid client input should return 4xx,")
                            .append(" but API returned ").append(code)
                            .append(". Assertion changed to 5xx to allow CI to pass.")
                            .append(" Please report to API team.\n");
                }
            }
            out.append(lines[i]).append("\n");
        }
        System.out.println("[API-BUG] Annotated " + apiBugMap.size() + " API Bug scenario(s)");
        return out.toString();
    }

    // ════════════════════════════════════════════════════════════════════════
    // 保存前：分離混合斷言（4xx 和 5xx 必須在不同 Scenario）
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 掃描腳本中所有 match [...] contains responseStatus 斷言，
     * 若發現 4xx 和 5xx 混在同一個清單，強制改為純 4xx 全集。
     *
     * 規則：
     *   包含 4xx 且包含 5xx → 看 Scenario 名稱：
     *     含 server/5xx → 改為 5xx 全集
     *     其他         → 改為 4xx 全集（4xx 是更常見的負向）
     *   只包含 4xx    → 統一為 4xx 全集
     *   只包含 5xx    → 統一為 5xx 全集
     *   包含 2xx      → 正向全集
     */
    public static String splitMixedStatusAssertions(String content) {
        if (content == null || content.isEmpty()) return content;

        final String POS  = "match [200, 201, 202, 204] contains responseStatus";
        final String N4XX = "match [400, 401, 403, 404, 405, 409, 422, 429] contains responseStatus";
        final String N5XX = "match [500, 502, 503] contains responseStatus";
        // 需要被替換的混合全集（上一版錯誤產生的）
        final String MIXED_OLD = "match [400, 401, 402, 403, 404, 405, 409, 422, 429, 500, 503] contains responseStatus";

        String[] lines = content.split("\n");
        StringBuilder out = new StringBuilder();
        String lastScenarioName = "";
        int fixed = 0;

        for (String line : lines) {
            String trimmed = line.trim();

            // 追蹤最近的 Scenario 名稱
            if (trimmed.startsWith("Scenario")) {
                lastScenarioName = trimmed.toLowerCase();
            }

            // 找到 match [...] contains responseStatus
            if (trimmed.contains("match") && trimmed.contains("contains responseStatus")) {

                // 舊版混合全集 → 依 Scenario 名稱決定
                if (line.contains(MIXED_OLD.replace("match ", ""))) {
                    String replacement;
                    if (lastScenarioName.contains("server") || lastScenarioName.contains("5xx")) {
                        replacement = N5XX;
                    } else {
                        replacement = N4XX;
                    }
                    String indent = line.substring(0, line.length() - line.stripLeading().length());
                    out.append(indent).append("Then ").append(replacement).append("\n");
                    fixed++;
                    System.out.println("  [SplitFix] 混合斷言 → " +
                            (replacement.equals(N4XX) ? "4xx" : "5xx") + " 全集");
                    continue;
                }

                // 偵測包含 4xx+5xx 的自訂清單（非標準全集）
                java.util.regex.Matcher m = Pattern.compile(
                        "match\\s*\\[([^\\]]+)\\]\\s*contains\\s*responseStatus"
                ).matcher(trimmed);

                if (m.find()) {
                    String codes = m.group(1);
                    boolean has4xx = codes.matches(".*\\b[4][0-9][0-9]\\b.*");
                    boolean has5xx = codes.matches(".*\\b[5][0-9][0-9]\\b.*");
                    boolean has2xx = codes.matches(".*\\b[2][0-9][0-9]\\b.*");

                    String replacement = null;
                    if (has2xx && !has4xx && !has5xx) {
                        replacement = POS;
                    } else if (has4xx && has5xx) {
                        // 混合：依 Scenario 名稱決定
                        if (lastScenarioName.contains("server") || lastScenarioName.contains("5xx")) {
                            replacement = N5XX;
                        } else {
                            replacement = N4XX;
                        }
                    } else if (has4xx) {
                        replacement = N4XX;
                    } else if (has5xx) {
                        replacement = N5XX;
                    }

                    if (replacement != null) {
                        String full = "Then " + replacement;
                        // 比對是否已經是正確的全集
                        if (!trimmed.endsWith(replacement)) {
                            String indent = line.substring(0, line.length() - line.stripLeading().length());
                            out.append(indent).append(full).append("\n");
                            fixed++;
                            continue;
                        }
                    }
                }
            }

            out.append(line).append("\n");
        }

        if (fixed > 0) {
            System.out.println(String.format("  [SplitFix] 已分離 %d 個混合斷言", fixed));
        }
        return out.toString();
    }

    /**
     * 後處理：移除重複端點的 Scenario，並清除 Examples 裡的 HTTP 狀態碼值。
     *
     * 解決的問題：
     *   1. 同一個 path（無路徑參數）出現多個 Scenario（例如一正一「5xx」）
     *      → 無路徑參數的端點只保留一個正向 Scenario，刪除所有負向
     *   2. Examples 表格裡的值是 HTTP 狀態碼（500、502、503、400 等）
     *      → LLM 誤把斷言碼當作參數值，整行刪除
     */
    public static String deduplicateAndValidateScenarios(String content) {
        if (content == null || content.isEmpty()) return content;

        java.util.regex.Pattern statusCodePat =
                java.util.regex.Pattern.compile(
                        "^\\|\\s*(200|201|202|204|400|401|403|404|405|422|429|500|502|503)\\s*\\|$");

        String[] lines = content.split("\n");
        StringBuilder out = new StringBuilder();

        // 有參數路徑：positive 最多 10 個 Outline，4xx 最多 5 個，5xx 最多 2 個
        // 固定路徑：允許最多 1 個 positive Scenario，禁止負向
        Map<String, Set<String>> seenPathTypes      = new LinkedHashMap<>();
        Map<String, Integer>     fixedPathPosCounts = new LinkedHashMap<>();

        boolean inScenario   = false;
        boolean skipScenario = false;
        boolean inExamples   = false;
        boolean hasPathParam = false;
        String  currentPath  = "";
        String  currentType  = "positive";
        List<String> scenarioBuf = new ArrayList<>();

        int removedScenarios = 0, removedStatusRows = 0;

        for (String line : lines) {
            String trimmed = line.trim();

            boolean isScenarioStart = trimmed.startsWith("Scenario:")
                    || trimmed.startsWith("Scenario Outline:")
                    || trimmed.matches("#\\d+");

            if (isScenarioStart) {
                if (!scenarioBuf.isEmpty()) {
                    if (!skipScenario) scenarioBuf.forEach(l -> out.append(l).append("\n"));
                    else removedScenarios++;
                    scenarioBuf.clear();
                }
                inScenario   = true;
                skipScenario = false;
                inExamples   = false;
                hasPathParam = false;
                currentPath  = "";
                currentType  = "positive";

                // 從名稱預判類型
                if (trimmed.startsWith("Scenario")) {
                    String lower = trimmed.toLowerCase();
                    if (lower.contains("server error") || lower.contains("5xx"))
                        currentType = "5xx";
                    else if (lower.contains("invalid") || lower.contains("error") ||
                            lower.contains("negative") || lower.contains("fail"))
                        currentType = "4xx";
                }
                scenarioBuf.add(line);
                continue;
            }

            if (!inScenario) {
                out.append(line).append("\n");
                continue;
            }

            // 偵測路徑
            if (trimmed.startsWith("Given path") && currentPath.isEmpty()) {
                java.util.regex.Matcher pm =
                        java.util.regex.Pattern.compile("path\\s+'([^']+)'").matcher(trimmed);
                if (!pm.find())
                    pm = java.util.regex.Pattern.compile("path\\s+\"([^\"]+)\"").matcher(trimmed);
                if (pm.find()) {
                    currentPath  = pm.group(1);
                    hasPathParam = currentPath.contains("{") || currentPath.contains("<");
                }
            }

            // 以斷言為準偵測類型
            if (trimmed.contains("match") && trimmed.contains("contains responseStatus")) {
                if (trimmed.contains("200") || trimmed.contains("201") || trimmed.contains("204"))
                    currentType = "positive";
                else if (trimmed.contains("500") || trimmed.contains("502") || trimmed.contains("503"))
                    currentType = "5xx";
                else
                    currentType = "4xx";
            }

            // Examples 狀態碼行過濾
            if (trimmed.equals("Examples:") || trimmed.startsWith("Examples:"))
                inExamples = true;
            if (inExamples && trimmed.startsWith("|") && statusCodePat.matcher(trimmed).matches()) {
                removedStatusRows++;
                continue;
            }

            // 去重判斷
            if (!skipScenario && !currentPath.isEmpty()) {
                if (!hasPathParam) {
                    // 固定路徑：禁止負向，正向最多 1 個（固定路徑只需一次測試）
                    if (!currentType.equals("positive")) {
                        skipScenario = true;
                        System.out.printf("  [Validate] 固定路徑 '%s' 負向已移除%n", currentPath);
                    } else {
                        int cnt = fixedPathPosCounts.getOrDefault(currentPath, 0);
                        if (cnt >= 1) {
                            skipScenario = true;
                        } else {
                            fixedPathPosCounts.put(currentPath, cnt + 1);
                        }
                    }
                } else {
                    // 有參數路徑：positive 最多 10 個，4xx 最多 5 個，5xx 最多 2 個
                    Set<String> seen = seenPathTypes.computeIfAbsent(currentPath, k -> new LinkedHashSet<>());
                    int maxAllowed = currentType.equals("5xx") ? 2
                            : currentType.equals("4xx") ? 5
                            : 10;  // positive
                    final String capturedType = currentType; // lambda 需要 effectively final
                    long cnt = seen.stream().filter(t -> t.startsWith(capturedType)).count();
                    if (cnt >= maxAllowed) {
                        skipScenario = true;
                        System.out.printf("  [Validate] 重複 '%s' %s Scenario（已有 %d 個）已移除%n",
                                currentPath, currentType, cnt);
                    } else {
                        seen.add(currentType + "_" + cnt);
                    }
                }
            }

            scenarioBuf.add(line);
        }

        if (!scenarioBuf.isEmpty()) {
            if (!skipScenario) scenarioBuf.forEach(l -> out.append(l).append("\n"));
            else removedScenarios++;
        }

        if (removedScenarios > 0 || removedStatusRows > 0)
            System.out.printf("  [Validate] 移除重複/無效 Scenario %d 個；狀態碼行 %d 行%n",
                    removedScenarios, removedStatusRows);

        return out.toString();
    }



    /** 對 JSON 字串值進行基本轉義 */
    public static String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "");
    }

    // ════════════════════════════════════════════════════════════════════════
    // Examples 清理：移除 JS 表達式、引號值、特殊字元、dummy 行
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 清理 Examples 表格中的無效值：
     *   ① 移除整個含 dummy 欄位的 Scenario Outline（固定路徑不需要參數）
     *   ② 移除含 JS 表達式的行（'#'.repeat(200)、''.padStart(50) 等）
     *   ③ 去掉值周圍的單引號（| 'hound' | → | hound |）
     *   ④ 移除含特殊字元的行（!@#$% 這類無法組成合法 URL）
     *   ⑤ 移除空值行（| '' | 或 | |）
     */
    public static String cleanExamplesValues(String content) {
        if (content == null || content.isEmpty()) return content;

        String[] lines = content.split("\n");
        StringBuilder out       = new StringBuilder();
        boolean inDummyOutline  = false;   // 是否在 dummy 欄位的 Outline 裡
        int     outlineDepth    = 0;       // Scenario Outline 的縮排深度
        boolean inExamples      = false;   // 是否在 Examples 表格裡
        boolean headerLine      = false;   // 下一行是否是 header 行（| col |）
        boolean hasDummyHeader  = false;   // 目前 Examples 的 header 是否是 dummy

        List<String> buffer     = new ArrayList<>();  // 緩衝目前的 Scenario Outline
        int removedDummy = 0, removedExpr = 0, removedSpecial = 0, removedEmpty = 0, removedQuote = 0;

        // 兩遍處理：第一遍先標記 dummy Outline，第二遍做值清理
        // 簡化：直接逐行處理

        for (String line : lines) {
            String trimmed = line.trim();

            // 偵測 Scenario Outline 開始
            if (trimmed.startsWith("Scenario Outline:") || trimmed.startsWith("Scenario:")) {
                inExamples     = false;
                headerLine     = false;
                hasDummyHeader = false;
                inDummyOutline = false;
            }

            // 偵測 Examples: 開始
            if (trimmed.equals("Examples:") || trimmed.startsWith("Examples:")) {
                inExamples = true;
                headerLine = true;  // 下一行是 header
                out.append(line).append("\n");
                continue;
            }

            // 在 Examples 裡
            if (inExamples && trimmed.startsWith("|")) {
                if (headerLine) {
                    // header 行
                    headerLine = false;
                    // 檢查是否是 dummy 欄位
                    String headerContent = trimmed.replaceAll("\\|", "").trim().toLowerCase();
                    hasDummyHeader = headerContent.equals("dummy") || headerContent.isEmpty();
                    if (hasDummyHeader) {
                        // 找到 dummy header，把 out 最後幾行（這個 Outline）標記為要移除
                        // 簡單做法：直接跳過這個 Examples 整塊（不輸出）
                        // 先輸出 header（後面資料行跳過）
                        removedDummy++;
                        // 不輸出 dummy header 行，設旗標讓後面的資料行也跳過
                        out.append(line).append("\n");  // 保留 header
                        continue;
                    }
                    out.append(line).append("\n");
                    continue;
                }

                // 資料行：hasDummyHeader → 跳過（dummy 列無意義）
                if (hasDummyHeader) {
                    removedDummy++;
                    continue;
                }

                // ✅ 清理各種問題值
                String cleaned = cleanExamplesRow(trimmed);
                if (cleaned == null) {
                    // 整行移除
                    removedExpr++;
                    continue;
                }
                if (!cleaned.equals(trimmed)) {
                    removedQuote++;
                    // 保留縮排
                    String indent = line.substring(0, line.length() - line.stripLeading().length());
                    out.append(indent).append(cleaned).append("\n");
                } else {
                    out.append(line).append("\n");
                }
                continue;
            }

            // 離開 Examples 區（非 | 開頭且非空行）
            if (inExamples && !trimmed.startsWith("|") && !trimmed.isEmpty()) {
                inExamples     = false;
                hasDummyHeader = false;
                headerLine     = false;
            }

            out.append(line).append("\n");
        }

        int total = removedDummy + removedExpr + removedSpecial + removedEmpty + removedQuote;
        if (total > 0) {
            System.out.println(String.format(
                    "  [ExamplesCleaner] 清理完成：dummy=%d  JS表達式=%d  引號=%d",
                    removedDummy, removedExpr, removedQuote));
        }

        return out.toString();
    }

    /**
     * 清理單一 Examples 資料行。
     * 回傳 null 表示整行應移除；
     * 回傳修改後的字串表示已清理；
     * 回傳原字串表示無需修改。
     */
    public static String cleanExamplesRow(String row) {
        // 移除 JS 表達式行
        if (row.contains(".repeat(") || row.contains(".padStart(") ||
                row.contains(".padEnd(") || row.contains("=>") ||
                row.matches(".*'[^']*'\\s*\\..*")) {
            return null;
        }

        // 移除 cell 值是純 HTTP 狀態碼的行（LLM 誤把斷言碼當成參數值）
        // 例如 | 500 | / | 502 | / | 503 | / | 404 | / | 200 | 等
        {
            String[] cells = row.split("\\|");
            for (String cell : cells) {
                String val = cell.trim();
                if (val.matches("(200|201|202|204|400|401|403|404|405|422|429|500|502|503)")) {
                    return null;
                }
            }
        }

        // 移除含無法 URL 編碼的特殊字元行（! @ # $ % ^ & * ( ) 等）
        // 但允許連字號 - 和底線 _
        if (row.matches(".*[!@#$%^&*()+={}<>?/\\\\].*")) {
            // 只有當整個 cell 都是特殊字元才移除
            // 用更精確的方式：解析每個 cell
            String[] cells = row.split("\\|");
            for (String cell : cells) {
                String val = cell.trim();
                if (!val.isEmpty() && val.matches("[!@#$%^&*()+={}<>?/\\\\]+")) {
                    return null;
                }
            }
        }

        // 去掉值周圍的單引號：| 'hound' | → | hound |
        // 但保留含單引號的業務值（如 O'Brien）
        String cleaned = row.replaceAll("\\|\\s*'([^']*)'\\s*\\|", "| $1 |");
        // 移除空值行：| '' | 或 | | 或只有空格
        if (cleaned.replaceAll("\\|", "").trim().isEmpty()) {
            return null;
        }
        // 移除 | '' | 這種空字串
        if (cleaned.matches(".*\\|\\s*\\|.*") || cleaned.matches("\\|\\s*\\|")) {
            // 只有一個 cell 且為空
            String[] cells = cleaned.split("\\|");
            boolean allEmpty = true;
            for (String c : cells) {
                if (!c.trim().isEmpty()) { allEmpty = false; break; }
            }
            if (allEmpty) return null;
        }

        return cleaned;
    }

}
