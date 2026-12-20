package Karate.agent;

import Karate.micro.ServiceDependencyGraph;
import Karate.micro.SourceArchive;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** AI 生成 SDG：AI 提出的每一條都要經過程式檢查（Swagger 裡有、引用的程式碼真的在檔案裡）。 */
class SdgAgentTest {

    private static final String STUDENTS = """
            {"openapi":"3.0.0","servers":[{"url":"http://localhost:9101"}],"paths":{
              "/api/students":{"post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object",
                 "properties":{"studentId":{"type":"string"}}}}}},"responses":{"201":{"description":"ok"}}}},
              "/api/students/{studentId}":{"parameters":[{"name":"studentId","in":"path","required":true,"schema":{"type":"string"}}],
                 "get":{"responses":{"200":{"description":"ok"}}},"delete":{"responses":{"204":{"description":"ok"}}}}}}
            """;

    private static final String ENROLLMENTS = """
            {"openapi":"3.0.0","servers":[{"url":"http://localhost:9103"}],"paths":{
              "/api/courses/{courseId}/enrollments":{"parameters":[{"name":"courseId","in":"path","required":true,"schema":{"type":"integer"}}],
                 "post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object","required":["studentId"],
                   "properties":{"studentId":{"type":"string"}}}}}},"responses":{"201":{"description":"ok"}}}}}}
            """;

    private static final String CONTROLLER = """
            class EnrollmentController {
                Reply create(int courseId, Body b) {
                    Downstream.Reply r = Downstream.get("學生", services.students, "/api/students/" + b.studentId);
                    Downstream.post("通知", services.notifier, "/api/notifications", Map.of());
                }
            }
            """;

    private static final String ODG = """
            {"nodes":[{"id":1,"label":"POST /api/students"},{"id":3,"label":"POST /api/courses/{courseId}/enrollments"}],
             "edges":[{"from":3,"to":1,"label":"StudentId"}]}
            """;

    private static final String REPLY = """
            好的，以下是 SDG：
            ```json
            {"dependencies":[
              {"from":"enrollments","operation":"post /api/courses/{courseId}/enrollments","param":"studentId","to":"students",
               "resource":"/api/students/{studentId}",
               "evidence":{"file":"EnrollmentController.java","quote":"Downstream.Reply r = Downstream.get(\\"學生\\", services.students, \\"/api/students/\\" + b.studentId);"}},
              {"from":"enrollments","operation":"POST /api/courses/{courseId}/enrollments","to":"notifier",
               "evidence":{"file":"src/main/java/micro/enrollments/EnrollmentController.java","quote":"Downstream.post(\\"通知\\", services.notifier, \\"/api/notifications\\", Map.of());"}},
              {"from":"enrollments","operation":"POST /api/courses/{courseId}/enrollments","param":"courseId","to":"students",
               "resource":"/api/students/{studentId}",
               "evidence":{"file":"EnrollmentController.java","quote":"checkCourse(courseId); // 這行不在檔案裡"}},
              {"from":"enrollments","operation":"POST /api/courses/{courseId}/enrollments","param":"teacherId","to":"students",
               "resource":"/api/students/{studentId}","evidence":{"file":"EnrollmentController.java","quote":"x"}},
              {"from":"enrollments","operation":"POST /api/courses/{courseId}/enrollments","param":"studentId","to":"teachers",
               "resource":"/api/teachers/{id}","evidence":{"file":"EnrollmentController.java","quote":"y"}},
              {"from":"enrollments","operation":"POST /api/courses/{courseId}/enrollments","param":"studentId","to":"students",
               "resource":"/internal/students/{studentId}","evidence":{"file":"EnrollmentController.java","quote":"z"}}
            ]}
            ```
            """;

    private static Map<String, String> services() {
        Map<String, String> s = new LinkedHashMap<>();
        s.put("students.json", STUDENTS);
        s.put("enrollments.json", ENROLLMENTS);
        return s;
    }

    private static Map<String, String> sources() {
        Map<String, String> s = new LinkedHashMap<>();
        s.put("src/main/java/micro/enrollments/EnrollmentController.java", CONTROLLER);
        s.put("src/test/java/micro/EnrollmentTest.java", "class EnrollmentTest { /* services.students */ }");
        s.put("README.md", "# 說明");
        return s;
    }

    @Test
    void everyDependencyIsCheckedAgainstTheSwaggersAndTheCode() {
        AtomicReference<String> sent = new AtomicReference<>();
        SdgAgent.Result r = new SdgAgent(req -> { sent.set(req); return REPLY; }).generate(services(), ODG, sources());

        // 送給 AI 的內容：服務的操作、跨服務的 ODG 邊、原始碼；測試和文件不送
        assertTrue(sent.get().contains("POST /api/courses/{courseId}/enrollments　參數：courseId（path）、studentId（body）"), sent.get());
        assertTrue(sent.get().contains("POST /api/courses/{courseId}/enrollments（enrollments）用到 POST /api/students（students）的 StudentId"), sent.get());
        assertTrue(sent.get().contains("=== 檔案：src/main/java/micro/enrollments/EnrollmentController.java ==="));
        assertFalse(sent.get().contains("EnrollmentTest"), "測試程式不送");
        assertEquals(List.of("src/main/java/micro/enrollments/EnrollmentController.java"), r.filesUsed());
        assertTrue(r.filesSkipped().get(0).contains("測試或建置產物"), r.filesSkipped().toString());

        Map<String, SdgAgent.Checked> byParam = new LinkedHashMap<>();
        for (SdgAgent.Checked c : r.edges()) byParam.put(c.param() + "→" + c.to() + " " + c.resource(), c);
        // 只寫檔名、方法小寫也認得；引用的那行真的在檔案裡 → 已確認
        assertEquals(SdgAgent.Status.CONFIRMED, byParam.get("studentId→students /api/students/{studentId}").status());
        assertEquals("POST /api/courses/{courseId}/enrollments", byParam.get("studentId→students /api/students/{studentId}").operation());
        // 呼叫沒有 Swagger 的服務：只記錄呼叫
        assertEquals(SdgAgent.Status.CONFIRMED, byParam.get("null→notifier null").status());
        assertTrue(byParam.get("null→notifier null").reason().contains("沒有上傳 Swagger"));
        // Swagger 都對，但引用的程式碼不在檔案裡 → 可疑
        assertEquals(SdgAgent.Status.SUSPICIOUS, byParam.get("courseId→students /api/students/{studentId}").status());
        // 參數不存在、服務不存在、資源路徑不在 Swagger 裡 → 不收
        assertTrue(byParam.get("teacherId→students /api/students/{studentId}").reason().contains("沒有參數 teacherId"));
        assertTrue(byParam.get("studentId→teachers /api/teachers/{id}").reason().contains("沒有叫 teachers 的服務"));
        assertTrue(byParam.get("studentId→students /internal/students/{studentId}").reason().contains("沒有路徑"));
        assertEquals(3, r.edges().stream().filter(c -> c.status() == SdgAgent.Status.REJECTED).count());
        assertEquals(SdgAgent.Status.CONFIRMED, r.edges().get(0).status(), "已確認的排前面");

        // SDG 檔只放已確認的，而且原本的 parse 讀得懂
        ServiceDependencyGraph g = ServiceDependencyGraph.parse(r.sdg());
        assertEquals(2, g.edges().size());
        assertEquals("reference", g.edges().get(0).kind());
        assertEquals("call", g.edges().get(1).kind());
        assertTrue(r.sdg().contains("白箱"), r.sdg());
    }

    @Test
    void aReplyThatIsNotJsonIsReportedNotThrown() {
        SdgAgent.Result r = new SdgAgent(req -> "抱歉，我看不懂").generate(services(), null, sources());
        assertTrue(r.edges().isEmpty());
        assertTrue(r.notes().get(0).contains("不是 JSON"), r.notes().toString());
    }

    @Test
    void missingInputsAreExplained() {
        SdgAgent agent = new SdgAgent(req -> REPLY);
        assertThrows(IllegalArgumentException.class, () -> agent.generate(Map.of("students.json", STUDENTS), null, sources()));
        assertThrows(IllegalArgumentException.class, () -> agent.generate(services(), null, Map.of()));
        assertThrows(IllegalStateException.class, () -> new SdgAgent((dev.langchain4j.model.chat.ChatModel) null).generate(services(), null, sources()));
    }

    @Test
    void aZipIsReadInMemoryWithoutItsTopFolderAndBinaries() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("project/src/A.java"));
            zip.write("class A {}".getBytes(StandardCharsets.UTF_8));
            zip.putNextEntry(new ZipEntry("project/logo.png"));
            zip.write(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0, 0});
            zip.putNextEntry(new ZipEntry("project/application.yml"));
            zip.write("students.url: http://localhost:9101".getBytes(StandardCharsets.UTF_8));
        }
        Map<String, String> out = new LinkedHashMap<>();
        List<String> skipped = new ArrayList<>();
        SourceArchive.read("project.zip", bytes.toByteArray(), out, skipped);
        assertEquals(List.of("src/A.java", "application.yml"), List.copyOf(out.keySet()));
    }
}
