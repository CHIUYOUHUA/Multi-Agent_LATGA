package Karate.micro;

import Karate.tools.SwaggerSpec;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 錯誤定位（報告第 16 頁第 5、6 項）：同一個操作，經過 gateway 和直接送到服務的結果對照。
 *
 * <ul>
 *   <li>經過 gateway 失敗、直接送到服務通過 → gateway 的錯</li>
 *   <li>直接送到服務也失敗 → 這個服務的錯（或它呼叫的服務、合約的錯，要再看被呼叫的服務自己的測試）</li>
 *   <li>只有跨服務測試失敗 → 服務之間的錯（參照、快取、反方向檢查）</li>
 * </ul>
 * 「失敗」是指正確版本通過、這一次失敗的列（和抓錯誤的算法一樣），所以正確版本本來就失敗的列不算。
 */
public final class Localization {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern PATH = Pattern.compile("^(?:Given |And |\\* )?path (.+)$");
    private static final Pattern METHOD = Pattern.compile("^(?:When |And |\\* )?method (\\w+)");

    /** 一列的結果：在哪份測試、哪個操作、是否失敗。 */
    public record Row(String target, String id, String operation, boolean failed) {}

    /** 一個操作的定位結果。 */
    public record Finding(String operation, String verdict, List<String> failedIn) {}

    private Localization() {}

    /**
     * @param baseline 正確版本：測試對象 → 每一列
     * @param run      開了錯誤的版本
     * @param owners   服務 → 它負責的操作
     */
    public static List<Finding> analyze(Map<String, List<Row>> baseline, Map<String, List<Row>> run,
                                        Map<String, Set<String>> owners) {
        Map<String, Set<String>> newFails = new TreeMap<>(); // 操作 → 在哪些對象新失敗
        for (Map.Entry<String, List<Row>> e : run.entrySet()) {
            Set<String> before = new LinkedHashSet<>();
            for (Row r : baseline.getOrDefault(e.getKey(), List.of())) if (r.failed()) before.add(r.id());
            for (Row r : e.getValue())
                if (r.failed() && !before.contains(r.id()))
                    newFails.computeIfAbsent(r.operation(), k -> new LinkedHashSet<>()).add(e.getKey());
        }
        List<Finding> out = new ArrayList<>();
        for (Map.Entry<String, Set<String>> e : newFails.entrySet()) {
            String op = e.getKey();
            Set<String> where = e.getValue();
            String owner = owners.entrySet().stream().filter(o -> o.getValue().contains(op)).map(Map.Entry::getKey).findFirst().orElse(null);
            boolean viaGateway = where.contains(MicroTargets.GATEWAY);
            boolean direct = owner != null && where.contains(owner);
            boolean cross = where.contains("cross-service");
            String verdict;
            if (direct) verdict = "service:" + owner;
            else if (viaGateway && owner != null && run.containsKey(owner)) verdict = "gateway";
            else if (cross && !viaGateway) verdict = "cross-service";
            else verdict = "unknown";
            out.add(new Finding(op, verdict, new ArrayList<>(where)));
        }
        return out;
    }

    /** 整個錯誤的結論：每個操作的結論數一數，最多的那個（同票時依 service、gateway、cross-service 的順序）。 */
    public static String overall(List<Finding> findings) {
        Map<String, Integer> votes = new LinkedHashMap<>();
        for (Finding f : findings) votes.merge(f.verdict().startsWith("service:") ? f.verdict() : f.verdict(), 1, Integer::sum);
        return votes.entrySet().stream()
                .filter(v -> !"unknown".equals(v.getKey()))
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey).orElse(findings.isEmpty() ? "none" : "unknown");
    }

    /**
     * 讀一個 Karate 報告資料夾（裡面的 .karate-json.txt），每一列對到 Swagger 的操作。
     * 一列送了好幾個請求（跨服務測試）時，用最後一個請求的操作。
     */
    public static List<Row> read(String target, Path reportDir, SwaggerSpec spec) throws IOException {
        List<Row> out = new ArrayList<>();
        try (Stream<Path> files = Files.list(reportDir)) {
            for (Path f : files.filter(p -> p.getFileName().toString().endsWith("karate-json.txt")).toList()) {
                JsonNode root = JSON.readTree(Files.readString(f, StandardCharsets.UTF_8));
                for (JsonNode s : root.path("scenarioResults")) {
                    String path = null, method = null;
                    for (JsonNode step : s.path("stepResults")) {
                        String text = step.path("step").path("text").asText("").trim();
                        String prefix = step.path("step").path("prefix").asText("");
                        String line = (prefix.isEmpty() ? "" : prefix + " ") + text;
                        Matcher p = PATH.matcher(line);
                        if (p.find()) path = literal(p.group(1));
                        Matcher m = METHOD.matcher(line);
                        if (m.find()) method = m.group(1).toUpperCase();
                    }
                    SwaggerSpec.Endpoint ep = path == null || method == null ? null : spec.matchEndpoint(method, path);
                    out.add(new Row(target, s.path("refId").asText(), ep == null ? "?" : ep.key, s.path("failed").asBoolean()));
                }
            }
        }
        return out;
    }

    /** 'a/' + x + '/b' 這種運算式，把變數換成 {x} 讓它還是對得到 Swagger 的路徑。 */
    static String literal(String expr) {
        StringBuilder s = new StringBuilder();
        for (String part : expr.split("\\s*\\+\\s*")) {
            String t = part.trim();
            if (t.startsWith("'") && t.endsWith("'") && t.length() >= 2) s.append(t, 1, t.length() - 1);
            else s.append("{x}");
        }
        return s.toString();
    }

    /**
     * 實驗用：java Karate.micro.Localization gateway.json 正確版本報告根目錄 錯誤版本報告根目錄 服務Swagger...
     * 報告根目錄下每個測試對象一個資料夾（gateway、students、...、cross-service）。
     */
    public static void main(String[] args) throws IOException {
        SwaggerSpec gateway = SwaggerSpec.parse(Files.readString(Paths.get(args[0]), StandardCharsets.UTF_8));
        Map<String, Set<String>> owners = new LinkedHashMap<>();
        for (int i = 3; i < args.length; i++)
            owners.put(MicroTargets.serviceName(args[i]), MicroTargets.operations(Files.readString(Paths.get(args[i]), StandardCharsets.UTF_8)));
        Map<String, List<Row>> base = readAll(Paths.get(args[1]), gateway);
        Map<String, List<Row>> run = readAll(Paths.get(args[2]), gateway);
        List<Finding> findings = analyze(base, run, owners);
        for (Finding f : findings) System.out.println("  " + f.operation() + " → " + f.verdict() + "  " + f.failedIn());
        System.out.println("結論：" + overall(findings));
    }

    private static Map<String, List<Row>> readAll(Path root, SwaggerSpec spec) throws IOException {
        Map<String, List<Row>> out = new LinkedHashMap<>();
        try (Stream<Path> dirs = Files.list(root)) {
            for (Path d : dirs.filter(Files::isDirectory).toList()) out.put(d.getFileName().toString(), read(d.getFileName().toString(), d, spec));
        }
        return out;
    }
}
