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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 微服務測試：每個要測的對象（gateway、每個服務）各跑一次原本的 LATGA 流程，
 * 有 SDG 時再加上跨服務的測試，最後全部放進一個 zip（每個對象一份 .feature）。
 *
 * <p>每個對象的 Background（base URL、清理資料的 afterScenario）不一樣，所以不合併成一份 .feature。
 *
 * <p>平行產生（2026-12-21）：gateway 和每個服務同時產生（每個對象各用一個產生器，最多 latga.micro.parallel 份），
 * 送到受測系統的請求排隊（{@link Karate.micro.RequestGate}）；全部完成後再補跨服務的測試，
 * 因為跨服務要用各服務 B 線確認過的基準列。
 */
@Service
public class MicroserviceRunner {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private org.springframework.beans.factory.config.AutowireCapableBeanFactory beans;

    /** 同時產生幾份（gateway 和各服務）；1 = 依序。 */
    @org.springframework.beans.factory.annotation.Value("${latga.micro.parallel:4}")
    int parallel = 4;

    /** 產生一個對象的腳本。 */
    public interface TargetGenerator {
        Karate.KarateGeneratorGPT.Output generate(List<FileData> files, String prompt,
                                                   List<Karate.micro.RelatedValues.Source> related) throws Exception;
    }

    /** 每個對象各建一個產生器：產生器身上有一次執行的狀態，平行時不能共用。 */
    private TargetGenerator generator() {
        return (files, prompt, related) -> {
            Karate.KarateGeneratorGPT g = beans.createBean(Karate.KarateGeneratorGPT.class);
            g.setRelatedValues(related);
            g.execute("structural", files, prompt);
            return g.lastOutput();
        };
    }

    /** 一個對象產生的結果。 */
    record TargetRun(Target target, String feature, Path metrics, long seconds, long queueMillis,
                     List<Karate.micro.RelatedValues.Source> related, Karate.tools.CaseCounts.Levels levels,
                     List<Karate.tools.CaseCounts.Operation> endpoints) {}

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
        ServiceDependencyGraph graph = graph(sdg);

        int n = Math.max(1, Math.min(parallel, targets.size()));
        say(progress, "同時產生 " + n + " 份；送到受測系統的請求排隊，一次一份");
        long start = System.currentTimeMillis();
        List<TargetRun> done = generateAll(targets, graph, serviceUrls, generator(), n, progress,
                Karate.micro.RelatedValues::get);
        for (TargetRun d : done) {
            Target t = d.target();
            features.put(t.name(), Karate.tools.CaseCounts.withHeader(tag(d.feature(), t.name()),
                    Karate.tools.CaseCounts.header(d.levels(), d.endpoints())));
            ObjectNode r = runs.addObject();
            r.put("name", t.name());
            r.put("serverUrl", t.serverUrl());
            r.put("operations", t.operations().size());
            r.put("seconds", d.seconds());
            r.put("queueSeconds", d.queueMillis() / 1000);
            r.put("scenarios", d.levels().total());
            r.set("levels", levelsJson(d.levels()));
            ArrayNode endpoints = r.putArray("endpoints");
            for (Karate.tools.CaseCounts.Operation e : d.endpoints()) {
                ObjectNode o = endpoints.addObject();
                o.put("endpoint", e.key());
                o.put("cases", e.levels().total());
                o.set("levels", levelsJson(e.levels()));
            }
            ArrayNode rel = r.putArray("relatedValues");
            d.related().forEach(x -> rel.add(x.param() + " ← " + x.url() + "（" + x.values().size() + " 個）"));
            if (d.metrics() != null) {
                r.put("metrics", d.metrics().getFileName().toString());
                collectBases(d.metrics(), t.name(), bases);
            }
        }
        long seconds = (System.currentTimeMillis() - start) / 1000;
        summary.put("parallel", n);
        summary.put("generateSeconds", seconds);
        say(progress, "gateway 和各服務全部完成：" + seconds + " 秒（同時 " + n + " 份）");

        crossService(gateway, services, sdg, where, features, summary, bases, progress);
        counts(summary, progress);
        return new Result(features, summary);
    }

    /**
     * 同時產生每個對象的腳本，回傳的順序和 targets 一樣。任何一個失敗就停掉其他的，丟出那個錯誤。
     * @param fetch GET 一個網址（取參照的真實值），失敗回傳 null
     */
    static List<TargetRun> generateAll(List<Target> targets, ServiceDependencyGraph graph, Map<String, String> serviceUrls,
                                       TargetGenerator generator, int parallel,
                                       java.util.function.Consumer<String> progress,
                                       java.util.function.Function<String, String> fetch) throws Exception {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(
                Math.max(1, Math.min(parallel, targets.size())), r -> {
                    Thread t = new Thread(r, "LATGA-micro-" + seq.incrementAndGet());
                    t.setDaemon(true);
                    t.setContextClassLoader(cl);   // Spring / Karate 載入資源會用到
                    return t;
                });
        try {
            java.util.concurrent.CompletionService<TargetRun> cs = new java.util.concurrent.ExecutorCompletionService<>(pool);
            Map<java.util.concurrent.Future<TargetRun>, Target> submitted = new java.util.HashMap<>();
            for (int i = 0; i < targets.size(); i++) {
                Target t = targets.get(i);
                int index = i;
                submitted.put(cs.submit(() -> generateOne(t, index, targets.size(), graph, serviceUrls, generator, progress, fetch)), t);
            }
            Map<String, TargetRun> out = new java.util.HashMap<>();
            for (int k = 0; k < targets.size(); k++) {
                java.util.concurrent.Future<TargetRun> f = cs.take();
                try {
                    TargetRun r = f.get();
                    out.put(r.target().name(), r);
                } catch (java.util.concurrent.ExecutionException e) {
                    Throwable cause = e.getCause() == null ? e : e.getCause();
                    say(progress, "  " + submitted.get(f).name() + " 失敗，停掉其他的：" + cause);
                    if (cause instanceof Exception ex) throw ex;
                    throw e;
                }
            }
            return targets.stream().map(t -> out.get(t.name())).toList();
        } finally {
            pool.shutdownNow();
        }
    }

    private static TargetRun generateOne(Target t, int index, int total, ServiceDependencyGraph graph,
                                         Map<String, String> serviceUrls, TargetGenerator generator,
                                         java.util.function.Consumer<String> progress,
                                         java.util.function.Function<String, String> fetch) throws Exception {
        Karate.micro.RequestGate.join(t.name());   // 這個對象（和它開出來的執行緒）送的請求排隊
        Karate.micro.RequestGate.resetWaited(t.name());
        try {
            say(progress, "[" + (index + 1) + "/" + total + "] 產生 " + t.name() + " 的測試（" + t.serverUrl() + "，"
                    + t.operations().size() + " 個操作）");
            long start = System.currentTimeMillis();
            List<FileData> files = new ArrayList<>();
            files.add(new FileData(t.swaggerFileName(), t.swagger()));
            if (t.odg() != null) files.add(new FileData(t.name() + "-odg.json", t.odg()));
            // 單獨測一個服務時，它參照的資料在別的服務：依服務相依圖到那邊取真實的值
            List<Karate.micro.RelatedValues.Source> related = MicroTargets.GATEWAY.equals(t.name()) ? List.of()
                    : Karate.micro.RelatedValues.sources(graph, t.name(), serviceUrls, fetch);
            if (!related.isEmpty())
                say(progress, "  " + t.name() + " 參照別的服務的資料，取真實的值：" + related.stream()
                        .map(x -> x.param() + "（" + x.service() + "，" + x.values().size() + " 個）").toList());
            String prompt = Karate.micro.RelatedValues.prompt(related);
            Karate.KarateGeneratorGPT.Output o = generator.generate(files, prompt.isEmpty() ? null : prompt, related);
            if (o == null || o.feature() == null) throw new IllegalStateException(t.name() + " 沒有產生 .feature");
            Karate.tools.CaseCounts.Levels levels = Karate.tools.CaseCounts.levels(o.feature());
            List<Karate.tools.CaseCounts.Operation> endpoints = Karate.tools.CaseCounts.byOperation(o.feature(),
                    Karate.tools.SwaggerSpec.parse(t.swagger()));
            long seconds = (System.currentTimeMillis() - start) / 1000;
            long queue = Karate.micro.RequestGate.waitedMillis(t.name());
            say(progress, "  " + t.name() + " 完成：" + levels.describe() + "，" + seconds + " 秒（排隊等送請求 " + queue / 1000 + " 秒）");
            return new TargetRun(t, o.feature(), o.metrics(), seconds, queue, related, levels, endpoints);
        } finally {
            Karate.micro.RequestGate.leave();
        }
    }

    /**
     * 跨服務的測試：依使用者給的 SDG 檔（沒有就跳過，可以先用「AI 生成 SDG」產生一份）。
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

        ServiceDependencyGraph graph = graph(sdg);
        if (graph == null || graph.edges().isEmpty() || variants.isEmpty()) {
            String why = graph == null ? "沒有提供 SDG 檔，不知道服務之間的相依（可以先用「AI 生成 SDG」產生一份）"
                    : graph.edges().isEmpty() ? "SDG 檔裡沒有任何相依" : "沒有可以送測試的對象";
            r.put("skipped", why);
            say(progress, "跳過跨服務的測試：" + why);
            return out;
        }
        say(progress, "依服務相依圖（SDG）產生跨服務的測試：" + graph.edges().size() + " 條相依");
        // 先找那個服務自己的 Swagger：兩個服務有同名操作時才不會拿錯
        java.util.function.BiFunction<String, String, Karate.tools.SwaggerSpec> specOf = (service, op) -> {
            Karate.tools.SwaggerSpec own = specs.get(service);
            if (own != null && own.endpoint(op) != null) return own;
            for (Karate.tools.SwaggerSpec s : specs.values()) if (s.endpoint(op) != null) return s;
            return gatewaySpec != null && gatewaySpec.endpoint(op) != null ? gatewaySpec : null;
        };
        ObjectNode edgeCounts = r.putObject("edgeCounts");   // 相依邊：參照會產生測試，呼叫只記錄
        long references = graph.edges().stream().filter(e -> "reference".equals(e.kind())).count();
        edgeCounts.put("total", graph.edges().size());
        edgeCounts.put("references", references);
        edgeCounts.put("calls", graph.edges().size() - references);
        ArrayNode callList = r.putArray("calls");
        graph.edges().stream().filter(e -> !"reference".equals(e.kind())).forEach(e -> callList.add(e.describe()));
        ObjectNode rows = r.putObject("scenarios");
        ObjectNode perRelation = r.putObject("relations");
        for (Map.Entry<String, Map<String, String>> v : variants.entrySet()) {
            ServiceDependencyGraph.Generated g = graph.generate(specOf, v.getValue(), bases, getStatus);
            String cross = g.feature();
            if (!"cross-service".equals(v.getKey())) cross = cross.replace("@target-cross-service", "@target-" + v.getKey());
            out.put(v.getKey(), cross);
            rows.put(v.getKey(), g.cases());
            ArrayNode list = perRelation.putArray(v.getKey());
            for (ServiceDependencyGraph.Relation x : g.relations()) {
                ObjectNode o = list.addObject();
                o.put("relation", x.edge().describe());
                o.put("cases", x.cases());
                if (x.note() != null) o.put("note", x.note());
            }
            say(progress, "  " + v.getKey() + " 完成：" + g.describe());
            for (ServiceDependencyGraph.Relation x : g.relations()) say(progress, "    " + x.describe());
        }
        ArrayNode edges = r.putArray("edges");
        graph.edges().forEach(e -> edges.add(e.describe()));
        ArrayNode notes = r.putArray("notes");
        java.util.Set<String> skipped = new java.util.LinkedHashSet<>(graph.notes()); // 每產生一份就記一次，去掉重複
        skipped.forEach(notes::add);
        if (!skipped.isEmpty()) say(progress, "  跳過 " + skipped.size() + " 項（見 summary.json）");
        return out;
    }

    private static ObjectNode levelsJson(Karate.tools.CaseCounts.Levels l) {
        ObjectNode o = JSON.createObjectNode();
        o.put("important", l.important());
        o.put("medium", l.medium());
        o.put("minor", l.minor());
        if (l.unlabeled() > 0) o.put("unlabeled", l.unlabeled());
        o.put("knownIssue", l.knownIssue());
        o.put("unconfirmed", l.unconfirmed());
        return o;
    }

    /**
     * 每份腳本的案例數放在 summary.counts（網頁的結果頁用這個），log 也寫一次。
     * 各服務：總數和重要、中等、次要，再列每個端點各幾個；跨服務：總數、幾條相依邊，和每一條的案例數。
     */
    static void counts(ObjectNode summary, java.util.function.Consumer<String> progress) {
        ObjectNode c = summary.putObject("counts");
        ArrayNode scripts = c.putArray("scripts");
        List<String> log = new ArrayList<>(List.of("案例數："));
        for (com.fasterxml.jackson.databind.JsonNode t : summary.path("targets")) {
            ObjectNode o = scripts.addObject();
            o.put("script", t.path("name").asText());
            o.put("cases", t.path("scenarios").asInt());
            o.set("levels", t.path("levels"));
            o.set("endpoints", t.path("endpoints"));
            com.fasterxml.jackson.databind.JsonNode l = t.path("levels");
            log.add("  " + t.path("name").asText() + "：" + t.path("scenarios").asInt() + " 個" + levelsText(l)
                    + "，" + t.path("endpoints").size() + " 個端點");
            for (com.fasterxml.jackson.databind.JsonNode e : t.path("endpoints"))
                log.add("    " + e.path("cases").asInt() + " 個：" + e.path("endpoint").asText() + levelsText(e.path("levels")));
        }
        com.fasterxml.jackson.databind.JsonNode cross = summary.path("crossService");
        cross.path("scenarios").fields().forEachRemaining(v -> {
            ObjectNode o = scripts.addObject();
            o.put("script", v.getKey());
            o.put("cases", v.getValue().asInt());
            com.fasterxml.jackson.databind.JsonNode rel = cross.path("relations").path(v.getKey());
            o.set("relations", rel);
            o.set("calls", cross.path("calls"));
            com.fasterxml.jackson.databind.JsonNode edges = cross.path("edgeCounts");
            o.set("edgeCounts", edges);
            log.add("  " + v.getKey() + "：" + v.getValue().asInt() + " 個，" + edges.path("total").asInt() + " 條相依邊（參照 "
                    + edges.path("references").asInt() + "、呼叫 " + edges.path("calls").asInt() + "）");
            for (com.fasterxml.jackson.databind.JsonNode x : rel)
                log.add("    " + x.path("cases").asInt() + " 個：" + x.path("relation").asText()
                        + (x.hasNonNull("note") ? "（" + x.path("note").asText() + "）" : ""));
            for (com.fasterxml.jackson.databind.JsonNode x : cross.path("calls"))
                log.add("    0 個：" + x.asText() + "，只記錄、不產生測試");
        });
        int all = 0;
        for (com.fasterxml.jackson.databind.JsonNode s : scripts) all += s.path("cases").asInt();
        c.put("total", all);
        log.add("  全部共 " + all + " 個");
        log.forEach(line -> say(progress, line));
    }

    private static String levelsText(com.fasterxml.jackson.databind.JsonNode l) {
        return "（重要 " + l.path("important").asInt() + "、中等 " + l.path("medium").asInt() + "、次要 " + l.path("minor").asInt() + "）";
    }

    /** 服務相依圖：使用者給的 SDG 檔；沒有時是 null（不用名稱推測）。 */
    static ServiceDependencyGraph graph(String sdg) {
        return sdg == null || sdg.isBlank() ? null : ServiceDependencyGraph.parse(sdg);
    }

    /** 指標檔裡 B 線的基準列（真的被 API 接受過的參數）：存「操作」和「對象名稱 操作」兩個鍵。 */
    private static void collectBases(Path metrics, String target, Map<String, Map<String, String>> bases) {
        try {
            com.fasterxml.jackson.databind.JsonNode b = JSON.readTree(metrics.toFile()).path("bLine").path("bases");
            b.fields().forEachRemaining(e -> {
                Map<String, String> values = new LinkedHashMap<>();
                e.getValue().fields().forEachRemaining(v -> values.put(v.getKey(), v.getValue().asText()));
                bases.putIfAbsent(e.getKey(), values);
                bases.put(target + " " + e.getKey(), values);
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
        return Karate.tools.CaseCounts.levels(feature).total();
    }

    private static void say(java.util.function.Consumer<String> progress, String message) {
        System.out.println("[微服務] " + message);
        if (progress != null) progress.accept(message);
    }
}
