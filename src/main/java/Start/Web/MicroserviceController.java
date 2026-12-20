package Start.Web;

import Karate.agent.SdgAgent;
import Karate.micro.MicroTargets;
import Karate.micro.SourceArchive;
import Start.Common.MicroserviceRunner;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 微服務測試的端點。
 *
 * <pre>
 * POST /api/latga/micro          直接等結果，回傳 zip（給腳本用）
 * POST /api/latga/micro/start    背景執行，回傳 jobId（給前端用）
 * GET  /api/latga/micro/status/{jobId}  進度
 * GET  /api/latga/micro/result/{jobId}  zip
 * POST /api/latga/micro/sdg      沒有 SDG 時，用 AI 讀專案程式產生一份（回傳 JSON，給前端的「AI 生成 SDG」卡片）
 * </pre>
 *
 * 參數：gateway（gateway 的 Swagger，可以沒有）、services（每個服務的 Swagger，可以多份）、
 * odg（整個系統的 ODG，可以沒有）、sdg（服務相依圖，可以沒有，沒有就不產生跨服務的測試）、
 * target（gateway、services、both，預設 both）。
 */
@RestController
@RequestMapping("/api/latga/micro")
public class MicroserviceController {

    @Autowired
    private MicroserviceRunner runner;

    /** AI 生成 SDG 用的模型；沒有設定時那張卡片會顯示原因。 */
    @Autowired(required = false)
    private dev.langchain4j.model.chat.ChatModel agentChatModel;

    /** 一次只跑一個：LATGA 的輸出資料夾和指標檔是共用的。 */
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();

    private static final class Job {
        final List<String> progress = new ArrayList<>();
        volatile boolean done;
        volatile String error;
        volatile byte[] zip;
        volatile String fileName;
        volatile Object counts;   // summary.json 的 counts：每份腳本的案例數，結果頁顯示
        final long start = System.currentTimeMillis();
    }

    private record Input(Map.Entry<String, String> gateway, Map<String, String> services, String odg, String sdg,
                         MicroTargets.Where where) {}

    @PostMapping
    public ResponseEntity<byte[]> run(@RequestParam(value = "gateway", required = false) MultipartFile gateway,
                                      @RequestParam(value = "services", required = false) MultipartFile[] services,
                                      @RequestParam(value = "odg", required = false) MultipartFile odg,
                                      @RequestParam(value = "sdg", required = false) MultipartFile sdg,
                                      @RequestParam(value = "target", required = false) String target) {
        try {
            Input in = input(gateway, services, odg, sdg, target);
            MicroserviceRunner.Result r = runner.run(in.gateway(), in.services(), in.odg(), in.sdg(), in.where(), null);
            return zip(r.zip(), fileName());
        } catch (IllegalArgumentException e) {
            return error(400, e.getMessage());
        } catch (Exception e) {
            e.printStackTrace();
            return error(500, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    @PostMapping("/start")
    public ResponseEntity<Map<String, Object>> start(@RequestParam(value = "gateway", required = false) MultipartFile gateway,
                                                     @RequestParam(value = "services", required = false) MultipartFile[] services,
                                                     @RequestParam(value = "odg", required = false) MultipartFile odg,
                                                     @RequestParam(value = "sdg", required = false) MultipartFile sdg,
                                                     @RequestParam(value = "target", required = false) String target) {
        Input in;
        try {
            in = input(gateway, services, odg, sdg, target);
            MicroTargets.plan(in.gateway(), in.services(), in.odg(), in.where());
        } catch (IllegalArgumentException | IOException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
        String id = UUID.randomUUID().toString().substring(0, 8);
        Job job = new Job();
        jobs.put(id, job);
        worker.submit(() -> {
            try {
                MicroserviceRunner.Result r = runner.run(in.gateway(), in.services(), in.odg(), in.sdg(), in.where(),
                        m -> { synchronized (job.progress) { job.progress.add(m); } });
                job.zip = r.zip();
                job.counts = r.summary().path("counts");
                job.fileName = fileName();
            } catch (Exception e) {
                e.printStackTrace();
                job.error = e.getClass().getSimpleName() + ": " + e.getMessage();
            } finally {
                job.done = true;
            }
        });
        return ResponseEntity.ok(Map.of("jobId", id));
    }

    /**
     * AI 生成 SDG：services（每個服務的 Swagger，兩份以上）、odg（可以沒有）、source（專案程式，zip 或好幾個原始碼檔）。
     * 回傳每一條相依的檢查結果（已確認、可疑、不收）和只有已確認的 SDG 檔。這一步會讀原始碼（白箱資訊）。
     */
    @PostMapping("/sdg")
    public ResponseEntity<Map<String, Object>> sdg(@RequestParam(value = "services", required = false) MultipartFile[] services,
                                                   @RequestParam(value = "odg", required = false) MultipartFile odg,
                                                   @RequestParam(value = "source", required = false) MultipartFile[] source) {
        try {
            Map<String, String> svc = new LinkedHashMap<>();
            if (services != null) for (MultipartFile f : services) if (!f.isEmpty()) svc.put(name(f), text(f));
            Map<String, String> files = new LinkedHashMap<>();
            List<String> unreadable = new ArrayList<>();
            if (source != null) for (MultipartFile f : source) if (!f.isEmpty()) SourceArchive.read(name(f), f.getBytes(), files, unreadable);
            long start = System.currentTimeMillis();
            SdgAgent.Result r = new SdgAgent(agentChatModel).generate(svc, odg == null || odg.isEmpty() ? null : text(odg), files);
            List<Map<String, Object>> edges = new ArrayList<>();
            for (SdgAgent.Checked e : r.edges()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("status", e.status().name().toLowerCase());
                m.put("kind", e.reference() ? "reference" : "call");
                m.put("describe", e.describe());
                m.put("reason", e.reason());
                m.put("dependency", SdgAgent.node(e));
                edges.add(m);
            }
            List<String> skipped = new ArrayList<>(unreadable);
            skipped.addAll(r.filesSkipped());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("edges", edges);
            out.put("sdg", r.sdg());
            out.put("notes", r.notes());
            out.put("filesUsed", r.filesUsed());
            out.put("filesSkipped", skipped);
            out.put("seconds", (System.currentTimeMillis() - start) / 1000);
            return ResponseEntity.ok(out);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (Exception e) {
            e.printStackTrace();
            return ResponseEntity.status(500).body(Map.of("error", e.getClass().getSimpleName() + ": " + e.getMessage()));
        }
    }

    @GetMapping("/status/{jobId}")
    public ResponseEntity<Map<String, Object>> status(@PathVariable String jobId) {
        Job job = jobs.get(jobId);
        if (job == null) return ResponseEntity.status(404).body(Map.of("error", "找不到這個工作"));
        Map<String, Object> out = new LinkedHashMap<>();
        synchronized (job.progress) { out.put("progress", new ArrayList<>(job.progress)); }
        out.put("done", job.done);
        out.put("seconds", (System.currentTimeMillis() - job.start) / 1000);
        if (job.error != null) out.put("error", job.error);
        if (job.counts != null) out.put("counts", job.counts);
        return ResponseEntity.ok(out);
    }

    @GetMapping("/result/{jobId}")
    public ResponseEntity<byte[]> result(@PathVariable String jobId) {
        Job job = jobs.get(jobId);
        if (job == null || !job.done || job.zip == null) return error(404, "還沒有結果");
        return zip(job.zip, job.fileName);
    }

    private static Input input(MultipartFile gateway, MultipartFile[] services, MultipartFile odg, MultipartFile sdg,
                               String target) throws IOException {
        Map<String, String> svc = new LinkedHashMap<>();
        if (services != null) for (MultipartFile f : services) if (!f.isEmpty()) svc.put(name(f), text(f));
        Map.Entry<String, String> gw = gateway == null || gateway.isEmpty() ? null
                : new AbstractMap.SimpleEntry<>(name(gateway), text(gateway));
        return new Input(gw, svc, odg == null || odg.isEmpty() ? null : text(odg),
                sdg == null || sdg.isEmpty() ? null : text(sdg), MicroTargets.Where.parse(target));
    }

    private static String name(MultipartFile f) {
        return f.getOriginalFilename() == null ? "swagger.json" : f.getOriginalFilename();
    }

    private static String text(MultipartFile f) throws IOException {
        return new String(f.getBytes(), StandardCharsets.UTF_8);
    }

    private static String fileName() {
        return "microservice_" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")) + ".zip";
    }

    private static ResponseEntity<byte[]> zip(byte[] zip, String fileName) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + fileName + "\"")
                .contentType(MediaType.parseMediaType("application/zip"))
                .body(zip);
    }

    private static ResponseEntity<byte[]> error(int status, String message) {
        String json = "{\"error\":" + com.fasterxml.jackson.databind.node.TextNode.valueOf(message) + "}";
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(json.getBytes(StandardCharsets.UTF_8));
    }
}
