package Start.Common;

import FileChooser.MultiFileChooser.FileData;
import Karate.micro.MicroTargets;
import Karate.micro.MicroTargets.Target;
import Karate.micro.ServiceDependencyGraph;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 微服務測試：每個要測的對象（gateway、每個服務）各跑一次原本的 LATGA 流程，
 * 有 SDG 時再加上跨服務的測試，最後全部放進一個 zip（每個對象一份 .feature）。
 *
 * <p>每個對象的 Background（base URL、清理資料的 afterScenario）不一樣，所以不合併成一份 .feature。
 */
@Service
public class MicroserviceRunner {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path KARATE_OUTPUT = Paths.get("output/karate");
    private static final Path METRICS_OUTPUT = Paths.get("output/metrics");

    @Autowired
    private ModeRunner modeRunner;

    /** 一次微服務測試的結果。 */
    public record Result(Map<String, String> features, ObjectNode summary) {
        /** zip：每個對象一份 .feature，加上 summary.json。 */
        public byte[] zip() throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ZipOutputStream z = new ZipOutputStream(bytes, StandardCharsets.UTF_8)) {
                for (Map.Entry<String, String> f : features.entrySet()) {
                    z.putNextEntry(new ZipEntry(f.getKey() + ".feature"));
                    z.write(f.getValue().getBytes(StandardCharsets.UTF_8));
                    z.closeEntry();
                }
                z.putNextEntry(new ZipEntry("summary.json"));
                z.write(JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(summary));
                z.closeEntry();
            }
            return bytes.toByteArray();
        }
    }

    /**
     * @param gateway  gateway 的 Swagger（檔名 → 內容），可以是 null
     * @param services 每個服務的 Swagger（檔名 → 內容）
     * @param odg      整個系統的 ODG，可以是 null
     * @param sdg      服務相依圖，可以是 null（沒有就不產生跨服務的測試）
     * @param where    從哪裡測
     * @param progress 每完成一步呼叫一次，給前端顯示進度，可以是 null
     */
    public Result run(Map.Entry<String, String> gateway, Map<String, String> services, String odg, String sdg,
                      MicroTargets.Where where, java.util.function.Consumer<String> progress) throws Exception {
        List<Target> targets = MicroTargets.plan(gateway, services, odg, where);
        Map<String, String> features = new LinkedHashMap<>();
        ObjectNode summary = JSON.createObjectNode();
        summary.put("where", where.name().toLowerCase());
        ArrayNode runs = summary.putArray("targets");
        Map<String, Map<String, String>> bases = new LinkedHashMap<>();
        say(progress, "要產生 " + targets.size() + " 份測試：" + targets.stream().map(Target::name).toList());
        // 單獨測一個服務時，它參照的資料在別的服務：依服務相依圖到那邊取真實的值
        Map<String, Karate.tools.SwaggerSpec> specs = new LinkedHashMap<>();
        Map<String, String> serviceUrls = new LinkedHashMap<>();
        for (Map.Entry<String, String> s : services.entrySet()) {
            Target st = MicroTargets.target(MicroTargets.serviceName(s.getKey()), s.getKey(), s.getValue(), null);
            specs.put(st.name(), Karate.tools.SwaggerSpec.parse(st.swagger()));
            serviceUrls.put(st.name(), st.serverUrl());
        }
        ServiceDependencyGraph graph = graph(sdg, specs);

        for (int i = 0; i < targets.size(); i++) {
            Target t = targets.get(i);
            say(progress, "[" + (i + 1) + "/" + targets.size() + "] 產生 " + t.name() + " 的測試（" + t.serverUrl() + "，"
                    + t.operations().size() + " 個操作）");
            long start = System.currentTimeMillis();
            FileTime before = FileTime.fromMillis(start - 1000);
            List<FileData> files = new ArrayList<>();
            files.add(new FileData(t.swaggerFileName(), t.swagger()));
            if (t.odg() != null) files.add(new FileData(t.name() + "-odg.json", t.odg()));
            List<Karate.micro.RelatedValues.Source> related = MicroTargets.GATEWAY.equals(t.name()) ? List.of()
                    : Karate.micro.RelatedValues.sources(graph, t.name(), serviceUrls, Karate.micro.RelatedValues::get);
            if (!related.isEmpty())
                say(progress, "  " + t.name() + " 參照別的服務的資料，取真實的值：" + related.stream()
                        .map(x -> x.param() + "（" + x.service() + "，" + x.values().size() + " 個）").toList());
            Karate.micro.RelatedValues.set(related);
            try {
                String prompt = Karate.micro.RelatedValues.prompt(related);
                modeRunner.run("structural", files, prompt.isEmpty() ? null : prompt);
            } finally {
                Karate.micro.RelatedValues.clear();
            }

            String feature = newest(KARATE_OUTPUT, ".feature", before)
                    .map(MicroserviceRunner::read)
                    .orElseThrow(() -> new IllegalStateException(t.name() + " 沒有產生 .feature"));
            features.put(t.name(), tag(feature, t.name()));
            ObjectNode r = runs.addObject();
            r.put("name", t.name());
            r.put("serverUrl", t.serverUrl());
            r.put("operations", t.operations().size());
            r.put("seconds", (System.currentTimeMillis() - start) / 1000);
            r.put("scenarios", countRows(feature));
            ArrayNode rel = r.putArray("relatedValues");
            related.forEach(x -> rel.add(x.param() + " ← " + x.url() + "（" + x.values().size() + " 個）"));
            Optional<Path> metrics = newest(METRICS_OUTPUT, ".json", before);
            metrics.ifPresent(m -> r.put("metrics", m.getFileName().toString()));
            metrics.ifPresent(m -> collectBases(m, bases));
            say(progress, "  " + t.name() + " 完成：" + r.get("scenarios").asInt() + " 列，" + r.get("seconds").asInt() + " 秒");
        }

        crossService(gateway, services, sdg, where, features, summary, bases, progress);
        return new Result(features, summary);
    }

    /**
     * 跨服務的測試：服務相依圖由 SDG 檔和名稱推測合起來（SDG 檔優先）。
     * 從 gateway 測時送到 gateway；只測服務時直接送到每個服務；
     * 兩種都測時兩份都產生（cross-service 送 gateway、cross-service-direct 直接送服務），
     * 錯誤定位才分得出「跨服務的測試失敗」是 gateway 還是服務的錯。
     */
    private void crossService(Map.Entry<String, String> gateway, Map<String, String> services, String sdg,
                              MicroTargets.Where where, Map<String, String> features, ObjectNode summary,
                              Map<String, Map<String, String>> bases, java.util.function.Consumer<String> progress) {
        features.putAll(crossFeatures(gateway, services, sdg, where, bases, summary.putObject("crossService"), progress, MicroserviceRunner::getStatus));
    }

    /** 產生跨服務的測試（名稱 → .feature），說明寫進 r。 */
    public static Map<String, String> crossFeatures(Map.Entry<String, String> gateway, Map<String, String> services, String sdg,
                                                    MicroTargets.Where where, Map<String, Map<String, String>> bases, ObjectNode r,
                                                    java.util.function.Consumer<String> progress,
                                                    java.util.function.Function<String, Integer> getStatus) {
        Map<String, String> out = new LinkedHashMap<>();
        Map<String, Karate.tools.SwaggerSpec> specs = new LinkedHashMap<>();
        Map<String, String> direct = new LinkedHashMap<>();
        for (Map.Entry<String, String> s : services.entrySet()) {
            Target t = MicroTargets.target(MicroTargets.serviceName(s.getKey()), s.getKey(), s.getValue(), null);
            specs.put(t.name(), Karate.tools.SwaggerSpec.parse(t.swagger()));
            direct.put(t.name(), t.serverUrl());
        }
        Karate.tools.SwaggerSpec gatewaySpec = gateway == null ? null : Karate.tools.SwaggerSpec.parse(gateway.getValue());
        Map<String, Map<String, String>> variants = new LinkedHashMap<>();
        if (gateway != null && where != MicroTargets.Where.SERVICES) {
            String g = MicroTargets.serverUrl(gateway.getValue());
            Map<String, String> viaGateway = new LinkedHashMap<>(direct);
            viaGateway.replaceAll((k, v) -> g);
            viaGateway.put(MicroTargets.GATEWAY, g);
            variants.put("cross-service", viaGateway);
        }
        if (where != MicroTargets.Where.GATEWAY && !direct.isEmpty())
            variants.put(variants.isEmpty() ? "cross-service" : "cross-service-direct", direct);

        ServiceDependencyGraph graph = graph(sdg, specs);
        if (graph == null || graph.edges().isEmpty() || variants.isEmpty()) {
            r.put("skipped", "沒有 SDG 檔，服務的 Swagger 也少於兩份，無法知道服務之間的相依");
            say(progress, "沒有服務相依圖，不產生跨服務的測試");
            return out;
        }
        say(progress, "依服務相依圖（SDG）產生跨服務的測試：" + graph.edges().size() + " 條相依");
        java.util.function.Function<String, Karate.tools.SwaggerSpec> specOf = op -> {
            for (Karate.tools.SwaggerSpec s : specs.values()) if (s.endpoint(op) != null) return s;
            return gatewaySpec != null && gatewaySpec.endpoint(op) != null ? gatewaySpec : null;
        };
        ObjectNode rows = r.putObject("scenarios");
        for (Map.Entry<String, Map<String, String>> v : variants.entrySet()) {
            String cross = graph.feature(specOf, v.getValue(), bases, getStatus);
            if (!"cross-service".equals(v.getKey())) cross = cross.replace("@target-cross-service", "@target-" + v.getKey());
            out.put(v.getKey(), cross);
            rows.put(v.getKey(), countRows(cross));
            say(progress, "  " + v.getKey() + " 完成：" + countRows(cross) + " 列");
        }
        ArrayNode edges = r.putArray("edges");
        graph.edges().forEach(e -> edges.add(e.describe() + "（" + ("sdg".equals(e.source()) ? "SDG 檔" : "名稱推測") + "）"));
        ArrayNode notes = r.putArray("notes");
        java.util.Set<String> skipped = new java.util.LinkedHashSet<>(graph.notes()); // 每產生一份就記一次，去掉重複
        skipped.forEach(notes::add);
        if (!skipped.isEmpty()) say(progress, "  跳過 " + skipped.size() + " 項（見 summary.json）");
        return out;
    }

    /** 服務相依圖：SDG 檔加上名稱推測（SDG 檔優先）；都沒有時是 null。 */
    static ServiceDependencyGraph graph(String sdg, Map<String, Karate.tools.SwaggerSpec> specs) {
        ServiceDependencyGraph graph = sdg == null || sdg.isBlank() ? null : ServiceDependencyGraph.parse(sdg);
        if (specs.size() >= 2) {
            ServiceDependencyGraph inferred = ServiceDependencyGraph.infer(specs);
            graph = graph == null ? inferred : graph.plus(inferred);
        }
        return graph;
    }

    /** 指標檔裡 B 線的基準列（真的被 API 接受過的參數）。 */
    private static void collectBases(Path metrics, Map<String, Map<String, String>> bases) {
        try {
            com.fasterxml.jackson.databind.JsonNode b = JSON.readTree(metrics.toFile()).path("bLine").path("bases");
            b.fields().forEachRemaining(e -> {
                Map<String, String> values = new LinkedHashMap<>();
                e.getValue().fields().forEachRemaining(v -> values.put(v.getKey(), v.getValue().asText()));
                bases.putIfAbsent(e.getKey(), values);
            });
        } catch (IOException e) {
            System.out.println("[微服務] 讀不到指標檔 " + metrics + "：" + e.getMessage());
        }
    }

    public static Integer getStatus(String url) {
        try {
            java.net.http.HttpResponse<Void> r = java.net.http.HttpClient.newHttpClient().send(
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).timeout(java.time.Duration.ofSeconds(5)).GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.discarding());
            return r.statusCode();
        } catch (Exception e) {
            return null;
        }
    }

    /** 每個 Scenario 加上這份測試對象的標籤，例如 @target-gateway、@target-students。 */
    static String tag(String feature, String target) {
        String t = "@target-" + target;
        StringBuilder out = new StringBuilder();
        String[] lines = feature.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.startsWith("Scenario")) {
                String prev = out.length() == 0 ? "" : lastLine(out);
                if (prev.trim().startsWith("@")) {
                    // 前一行已經是標籤，接在後面
                    out.setLength(out.length() - prev.length() - 1);
                    out.append(prev).append(' ').append(t).append('\n');
                } else {
                    out.append(line, 0, line.indexOf('S')).append(t).append('\n');
                }
            }
            out.append(line);
            if (i < lines.length - 1) out.append('\n');
        }
        return out.toString();
    }

    private static String lastLine(StringBuilder sb) {
        int end = sb.length() - 1; // 最後一個字元是換行
        int start = sb.lastIndexOf("\n", end - 1) + 1;
        return sb.substring(start, end);
    }

    /** 測試列數：Scenario 一列，Scenario Outline 是 Examples 的資料列數。 */
    static int countRows(String feature) {
        int rows = 0;
        boolean outline = false, header = false;
        for (String line : feature.split("\n")) {
            String s = line.trim();
            if (s.startsWith("Scenario Outline:")) { outline = true; continue; }
            if (s.startsWith("Scenario:")) { outline = false; rows++; continue; }
            if (outline && s.startsWith("Examples:")) { header = true; continue; }
            if (outline && s.startsWith("|")) {
                if (header) header = false; else rows++;
            }
        }
        return rows;
    }

    private static Optional<Path> newest(Path dir, String suffix, FileTime after) throws IOException {
        if (!Files.exists(dir)) return Optional.empty();
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(suffix))
                    .filter(p -> modified(p).compareTo(after) > 0)
                    .max(Comparator.comparing(MicroserviceRunner::modified));
        }
    }

    private static FileTime modified(Path p) {
        try {
            return Files.getLastModifiedTime(p);
        } catch (IOException e) {
            return FileTime.fromMillis(0);
        }
    }

    private static String read(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void say(java.util.function.Consumer<String> progress, String message) {
        System.out.println("[微服務] " + message);
        if (progress != null) progress.accept(message);
    }
}
