package Karate.tools;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 腳本的確定性清理（不呼叫 LLM）：移除不存在的端點、去重、統一斷言、清理 Examples。
 * 全部都是純函式，方便單獨測試，也讓 KarateGeneratorGPT 不用再帶著這些字串處理。
 *
 * 切區塊的規則：Scenario 宣告行前面連續的註解 / 空行 / tag（例如 #001）屬於這個 Scenario。
 */
public final class ScenarioCleaner {

    private ScenarioCleaner() {}

    private static final Pattern SCENARIO_LINE =
            Pattern.compile("^\\s*Scenario(\\s+Outline|\\s+Template)?\\s*:.*", Pattern.CASE_INSENSITIVE);
    private static final Pattern WHOLE_PATH_STEP = Pattern.compile(
            "^\\s*(?:Given|When|Then|And|But|\\*)\\s+path\\s+(['\"])([^'\"]+)\\1\\s*(?:#.*)?$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern METHOD_STEP = Pattern.compile(
            "^\\s*(?:Given|When|Then|And|But|\\*)\\s+method\\s+(\\w+)\\b.*", Pattern.CASE_INSENSITIVE);
    private static final Pattern INPUT_STEP = Pattern.compile(
            "^\\s*(?:Given|When|Then|And|But|\\*)\\s+(param|params|request|header|headers|form\\s+field|multipart)\\b.*",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern STATUS_MATCH = Pattern.compile(
            "match\\s*\\[([^\\]]+)\\]\\s*contains\\s*responseStatus", Pattern.CASE_INSENSITIVE);
    private static final Pattern STATUS_CODE_VALUE =
            Pattern.compile("200|201|202|204|400|401|403|404|405|409|422|429|500|502|503");

    /** 檔頭（第一個 Scenario 之前的內容）與每個 Scenario 區塊。 */
    private static final class Parts {
        final List<String> header = new ArrayList<>();
        final List<List<String>> blocks = new ArrayList<>();
    }

    private static Parts split(String content) {
        String[] lines = content.split("\r?\n", -1);
        List<Integer> starts = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            if (!SCENARIO_LINE.matcher(lines[i]).matches()) continue;
            int s = i;
            while (s > 0) {
                String prev = lines[s - 1].trim();
                if (prev.isEmpty() || prev.startsWith("#") || prev.startsWith("@")) s--;
                else break;
            }
            starts.add(s);
        }
        Parts parts = new Parts();
        int firstStart = starts.isEmpty() ? lines.length : starts.get(0);
        for (int i = 0; i < firstStart; i++) parts.header.add(lines[i]);
        for (int b = 0; b < starts.size(); b++) {
            int end = b + 1 < starts.size() ? starts.get(b + 1) : lines.length;
            List<String> block = new ArrayList<>();
            for (int i = starts.get(b); i < end; i++) block.add(lines[i]);
            parts.blocks.add(block);
        }
        return parts;
    }

    private static String join(Parts parts) {
        List<String> all = new ArrayList<>(parts.header);
        parts.blocks.forEach(all::addAll);
        String out = String.join("\n", all);
        return out.endsWith("\n") ? out : out + "\n";
    }

    /** 區塊裡第一個「整條路徑是單一字串」的 path 步驟；寫法是串接或多段時回傳 null（無從判斷）。 */
    private static String pathOf(List<String> block) {
        for (String l : block) {
            Matcher m = WHOLE_PATH_STEP.matcher(l);
            if (m.matches()) return m.group(2);
        }
        return null;
    }

    private static String methodOf(List<String> block) {
        for (String l : block) {
            Matcher m = METHOD_STEP.matcher(l);
            if (m.matches()) return m.group(1).toUpperCase();
        }
        return "";
    }

    /** positive / 4xx / 5xx：以斷言為準，沒有斷言才看名稱。 */
    private static String typeOf(List<String> block) {
        String name = "";
        for (String l : block) {
            if (SCENARIO_LINE.matcher(l).matches()) { name = l.toLowerCase(); break; }
        }
        for (String l : block) {
            Matcher m = STATUS_MATCH.matcher(l);
            if (!m.find()) continue;
            String codes = m.group(1);
            if (codes.matches(".*\\b2\\d\\d\\b.*")) return "positive";
            if (codes.matches(".*\\b5\\d\\d\\b.*") && !codes.matches(".*\\b4\\d\\d\\b.*")) return "5xx";
            return "4xx";
        }
        if (name.contains("server error") || name.contains("5xx")) return "5xx";
        if (name.contains("invalid") || name.contains("error")
                || name.contains("negative") || name.contains("fail")) return "4xx";
        return "positive";
    }

    /** 這個 Scenario 有沒有任何可變的輸入（佔位符、param、request、header ...）。 */
    private static boolean hasInput(List<String> block) {
        for (String l : block) {
            String t = l.trim();
            if (t.startsWith("#") || SCENARIO_LINE.matcher(l).matches()) continue;
            if (t.toLowerCase().startsWith("examples:")) return true;
            if (t.contains("<") && t.contains(">")) return true;
            if (INPUT_STEP.matcher(l).matches()) return true;
        }
        return false;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 移除 Swagger 裡不存在的端點
    // ════════════════════════════════════════════════════════════════════════

    public static String removeNonExistentEndpointScenarios(String content, Set<String> swaggerPaths) {
        if (content == null || content.isEmpty() || swaggerPaths == null || swaggerPaths.isEmpty())
            return content;
        Parts parts = split(content);
        int removed = 0;
        List<List<String>> kept = new ArrayList<>();
        for (List<String> block : parts.blocks) {
            String path = pathOf(block);
            if (path != null && !pathExists(path, swaggerPaths)) {
                removed++;
                System.out.println("[PATH-VALID] Removing non-existent endpoint: " + path);
                continue;
            }
            kept.add(block);
        }
        if (removed == 0) return content;
        parts.blocks.clear();
        parts.blocks.addAll(kept);
        System.out.println("[PATH-VALID] Removed " + removed + " scenario(s) with non-existent paths");
        return join(parts);
    }

    /**
     * 腳本的路徑是否對得上某個 Swagger 路徑。
     * 腳本可以多一段前綴（server 的 basePath），也可以把路徑參數寫成實際值（/pets/123）。
     */
    static boolean pathExists(String scriptPath, Set<String> swaggerPaths) {
        for (String sp : swaggerPaths)
            if (SwaggerSpec.pathMatches(scriptPath, sp)) return true;
        return false;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 去重
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 以「方法 + 路徑」為單位去重：
     *   - 完全沒有輸入的端點：只留 1 個正向 Scenario，負向全部移除（沒有東西可以違反）
     *   - 有輸入的端點：positive 最多 10 個、4xx 最多 5 個、5xx 最多 2 個
     *
     * @param dropStatusRows true = 順便移除單欄且值是 HTTP 狀態碼的 Examples 列（LLM 把斷言碼當參數）。
     *                       參數表填進來的值已驗證過（500 可能是合法邊界），合併之後要傳 false。
     */
    public static String deduplicateAndValidateScenarios(String content, boolean dropStatusRows) {
        if (content == null || content.isEmpty()) return content;
        Parts parts = split(content);
        Map<String, Integer> counts = new HashMap<>();
        List<List<String>> kept = new ArrayList<>();
        int removedScenarios = 0, removedRows = 0;

        for (List<String> block : parts.blocks) {
            String path = pathOf(block);
            if (path != null) {
                String key = methodOf(block) + " " + SkeletonMerger.segments(path);
                String type = typeOf(block);
                if (!hasInput(block) && !type.equals("positive")) {
                    removedScenarios++;
                    System.out.printf("  [Validate] 無輸入的端點 '%s' 負向已移除%n", key);
                    continue;
                }
                int cap = !hasInput(block) ? 1 : type.equals("5xx") ? 2 : type.equals("4xx") ? 5 : 10;
                int n = counts.merge(key + "|" + type, 1, Integer::sum);
                if (n > cap) {
                    removedScenarios++;
                    System.out.printf("  [Validate] '%s' %s Scenario 超過上限 %d 個，已移除%n", key, type, cap);
                    continue;
                }
            }
            if (dropStatusRows) {
                List<String> cleaned = dropSingleColumnStatusRows(block);
                removedRows += block.size() - cleaned.size();
                block = cleaned;
            }
            kept.add(block);
        }
        if (removedScenarios == 0 && removedRows == 0) return content;
        parts.blocks.clear();
        parts.blocks.addAll(kept);
        System.out.printf("  [Validate] 移除重複/無效 Scenario %d 個；狀態碼行 %d 行%n", removedScenarios, removedRows);
        return join(parts);
    }

    private static List<String> dropSingleColumnStatusRows(List<String> block) {
        List<String> out = new ArrayList<>();
        boolean inExamples = false, headerSeen = false;
        for (String l : block) {
            String t = l.trim();
            if (t.toLowerCase().startsWith("examples:")) { inExamples = true; headerSeen = false; out.add(l); continue; }
            if (inExamples && t.startsWith("|")) {
                if (!headerSeen) { headerSeen = true; out.add(l); continue; }
                String cell = t.replace("|", "").trim();
                if (STATUS_CODE_VALUE.matcher(cell).matches()) continue;
            }
            out.add(l);
        }
        return out;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 統一斷言：把混合或不完整的清單換成單一類別的全集
    // ════════════════════════════════════════════════════════════════════════

    public static String splitMixedStatusAssertions(String content) {
        if (content == null || content.isEmpty()) return content;
        String[] lines = content.split("\n", -1);
        StringBuilder out = new StringBuilder();
        String scenarioName = "";
        int fixed = 0;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (SCENARIO_LINE.matcher(line).matches()) scenarioName = line.toLowerCase();

            Matcher m = STATUS_MATCH.matcher(line);
            if (m.find()) {
                String replacement = canonicalMatch(m.group(1), scenarioName);
                if (replacement != null && !line.trim().endsWith(replacement)) {
                    String indent = line.substring(0, line.length() - line.stripLeading().length());
                    line = indent + "Then " + replacement;
                    fixed++;
                }
            }
            out.append(line);
            if (i < lines.length - 1) out.append('\n');
        }
        if (fixed > 0) System.out.printf("  [SplitFix] 已統一 %d 個斷言%n", fixed);
        return out.toString();
    }

    /** 狀態碼清單 → 該用哪個全集。混合時看 Scenario 名稱，看不出來就當 4xx。 */
    public static String canonicalMatch(String codes, String lowerScenarioName) {
        boolean has2xx = codes.matches(".*\\b2\\d\\d\\b.*");
        boolean has4xx = codes.matches(".*\\b4\\d\\d\\b.*");
        boolean has5xx = codes.matches(".*\\b5\\d\\d\\b.*");
        boolean serverNamed = lowerScenarioName.contains("server") || lowerScenarioName.contains("5xx");

        if (has2xx && !has4xx && !has5xx) return StatusSets.POSITIVE_MATCH;
        if (!has2xx && has4xx && !has5xx) return StatusSets.NEG_4XX_MATCH;
        if (!has2xx && !has4xx && has5xx) return StatusSets.NEG_5XX_MATCH;
        if (!has2xx && !has4xx) return null;
        if (has2xx && looksNegative(lowerScenarioName)) return StatusSets.NEG_4XX_MATCH;
        if (has2xx) return StatusSets.POSITIVE_MATCH;
        return serverNamed ? StatusSets.NEG_5XX_MATCH : StatusSets.NEG_4XX_MATCH;
    }

    private static boolean looksNegative(String lowerName) {
        return lowerName.contains("invalid") || lowerName.contains("negative") || lowerName.contains("error")
                || lowerName.contains("fail") || lowerName.contains("below") || lowerName.contains("above")
                || lowerName.contains("exceed") || lowerName.contains("not found") || lowerName.contains("nonexistent");
    }

    // ════════════════════════════════════════════════════════════════════════
    // Examples 清理：移除 JS 表達式、引號值、特殊字元、dummy 行
    // ════════════════════════════════════════════════════════════════════════

    /**
     * @param dropStatusLikeRows true = 任一格是 HTTP 狀態碼就刪整列（只適合 LLM 自己寫的值）。
     *                           參數表填進來的值已驗證過，要傳 false。
     */
    public static String cleanExamplesValues(String content, boolean dropStatusLikeRows) {
        if (content == null || content.isEmpty()) return content;

        StringBuilder out = new StringBuilder();
        boolean inExamples = false, headerLine = false, dummyHeader = false;
        int removedDummy = 0, removedRows = 0, cleanedCells = 0;

        String[] lines = content.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            String eol = i < lines.length - 1 ? "\n" : "";

            if (SCENARIO_LINE.matcher(line).matches()) {
                inExamples = false; headerLine = false; dummyHeader = false;
            }
            if (trimmed.startsWith("Examples:")) {
                inExamples = true; headerLine = true;
                out.append(line).append(eol);
                continue;
            }
            if (inExamples && trimmed.startsWith("|")) {
                if (headerLine) {
                    headerLine = false;
                    String header = trimmed.replace("|", "").trim().toLowerCase();
                    dummyHeader = header.equals("dummy") || header.isEmpty();
                    out.append(line).append(eol);
                    continue;
                }
                if (dummyHeader) { removedDummy++; continue; }

                String cleaned = cleanExamplesRow(trimmed, dropStatusLikeRows);
                if (cleaned == null) { removedRows++; continue; }
                if (!cleaned.equals(trimmed)) {
                    cleanedCells++;
                    out.append(line, 0, line.length() - line.stripLeading().length()).append(cleaned).append(eol);
                } else {
                    out.append(line).append(eol);
                }
                continue;
            }
            if (inExamples && !trimmed.isEmpty()) { inExamples = false; dummyHeader = false; headerLine = false; }
            out.append(line).append(eol);
        }
        if (removedDummy + removedRows + cleanedCells > 0)
            System.out.printf("  [ExamplesCleaner] dummy=%d  移除列=%d  清理引號=%d%n", removedDummy, removedRows, cleanedCells);
        return out.toString();
    }

    /** 清理單一 Examples 資料行。回傳 null 表示整行應移除。 */
    static String cleanExamplesRow(String row, boolean dropStatusLikeRows) {
        if (row.contains(".repeat(") || row.contains(".padStart(") || row.contains(".padEnd(")
                || row.contains("=>") || row.matches(".*'[^']*'\\s*\\..*")) return null;

        String[] cells = row.split("\\|");
        for (String cell : cells) {
            String val = cell.trim();
            if (dropStatusLikeRows && STATUS_CODE_VALUE.matcher(val).matches()) return null;
            // 整格都是符號是 LLM 亂寫的值；參數表的值是要測的（例如 {} 是空物件的 body），不能刪
            if (dropStatusLikeRows && !val.isEmpty() && val.matches("[!@#$%^&*()+={}<>?/\\\\]+")) return null;
        }

        // | 'value3' | → | value3 |（lookahead 才不會吃掉下一格的分隔線）
        String cleaned = row.replaceAll("\\|\\s*'([^'|]*)'\\s*(?=\\|)", "| $1 ");
        if (cleaned.replace("|", "").trim().isEmpty()) return null;
        return cleaned;
    }
}
