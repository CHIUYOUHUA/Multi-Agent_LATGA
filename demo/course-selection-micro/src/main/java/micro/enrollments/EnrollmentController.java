package micro.enrollments;

import com.fasterxml.jackson.databind.JsonNode;
import micro.common.ApiException;
import micro.common.Check;
import micro.common.Downstream;
import micro.common.Faults;
import micro.common.Services;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 選課服務的公開端點。選課時會呼叫：
 * 課程服務（課程在不在、人數上限、學分、時段）、學生服務（學生在不在），
 * 成功後呼叫通知服務（系統外的寄信平台）寄選課通知。
 */
@RestController
@RequestMapping("/api/courses/{courseId}/enrollments")
public class EnrollmentController {

    private static final Logger LOG = LoggerFactory.getLogger(EnrollmentController.class);
    private static final Pattern STUDENT_ID = Pattern.compile("^[A-Z]\\d{8}$");
    private static final Set<String> STATUSES = Set.of("enrolled", "dropped", "completed");
    private static final int MAX_NOTE = 200;
    /** 同一學期最多修幾學分 */
    static final int MAX_CREDITS_PER_SEMESTER = 25;

    private final EnrollmentStore store;
    private final Services services;
    private final Faults faults;
    /** 埋入的錯誤 M02 用：查過存在的學生記起來，之後不再問學生服務 */
    private final java.util.Set<String> knownStudents = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public EnrollmentController(EnrollmentStore store, Services services, Faults faults) {
        this.store = store;
        this.services = services;
        this.faults = faults;
    }

    @GetMapping
    public Map<String, Object> list(@PathVariable String courseId) {
        int id = Check.id(courseId, "courseId");
        course(id);
        List<Map<String, Object>> rows = store.find(e -> Objects.equals(e.get("courseId"), id));
        return Map.of("courseId", id, "total", rows.size(), "items", rows);
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> enroll(@PathVariable String courseId,
                                      @RequestHeader(value = "X-Request-Id", required = false) String requestId,
                                      @RequestBody(required = false) String body) {
        int id = Check.id(courseId, "courseId");
        String request = Check.uuidHeader(requestId, "X-Request-Id");
        JsonNode b = Check.object(body);
        Check.onlyFields(b, "選課", Set.of("studentId", "note"));
        String studentId = Check.pattern(b, "studentId", true, STUDENT_ID);
        String note = Check.text(b, "note", false, 0, MAX_NOTE);

        JsonNode course = course(id);
        // 埋入的錯誤 M01：沒有檢查參照的學生存不存在（沒有問學生服務）
        if (!faults.on("M01")) requireStudent(studentId);
        store.checkDuplicateAndCapacity(id, course.path("capacity").asInt(), studentId);
        checkCreditsAndSchedule(course, studentId);
        Map<String, Object> e = store.enroll(id, course.path("capacity").asInt(), studentId, note, request);
        notifyEnrolled(studentId, course);
        return e;
    }

    @GetMapping("/{enrollmentId}")
    public Map<String, Object> get(@PathVariable String courseId, @PathVariable String enrollmentId) {
        int c = Check.id(courseId, "courseId");
        int e = Check.id(enrollmentId, "enrollmentId");
        course(c);
        return store.get(c, e);
    }

    @PutMapping(value = "/{enrollmentId}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> update(@PathVariable String courseId, @PathVariable String enrollmentId,
                                      @RequestBody(required = false) String body) {
        int c = Check.id(courseId, "courseId");
        int e = Check.id(enrollmentId, "enrollmentId");
        JsonNode b = Check.object(body);
        Check.onlyFields(b, "選課", Set.of("status", "score"));
        String status = Check.oneOf(b, "status", true, STATUSES);
        JsonNode raw = b.get("score");
        Double score = raw == null || raw.isNull() ? null : Check.number(b, "score", true, 0, 100);
        if (score != null && !"completed".equals(status))
            throw ApiException.unprocessable("只有 completed 的紀錄可以有成績");
        course(c);
        return store.update(c, e, status, score);
    }

    @DeleteMapping("/{enrollmentId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void drop(@PathVariable String courseId, @PathVariable String enrollmentId) {
        int c = Check.id(courseId, "courseId");
        int e = Check.id(enrollmentId, "enrollmentId");
        course(c);
        store.drop(c, e);
    }

    // ── 跨服務的呼叫 ──

    /** 課程服務：課程不存在回 404，其他錯誤當成課程服務暫時無法使用。 */
    private JsonNode course(int courseId) {
        Downstream.Reply r = Downstream.get("課程", services.courses, "/internal/courses/" + courseId);
        if (r.status() == 404) throw ApiException.notFound("找不到課程 " + courseId);
        if (!r.ok()) throw ApiException.unavailable("課程服務暫時無法使用");
        return r.body();
    }

    /** 學生服務：學生不存在回 404。 */
    private void requireStudent(String studentId) {
        // 埋入的錯誤 M02：查過存在的學生放在快取，學生刪掉後快取沒有更新，還能選課
        if (faults.on("M02") && knownStudents.contains(studentId)) return;
        Downstream.Reply r = Downstream.get("學生", services.students, "/api/students/" + studentId);
        if (r.status() == 404) throw ApiException.notFound("找不到學生 " + studentId);
        if (!r.ok()) throw ApiException.unavailable("學生服務暫時無法使用");
        if (faults.on("M02")) knownStudents.add(studentId);
    }

    /** 同學期的學分上限和上課時段衝突，要用到這個學生其他課的資料，一門一門問課程服務。 */
    private void checkCreditsAndSchedule(JsonNode course, String studentId) {
        int credits = course.path("credits").asInt();
        int courseId = course.path("courseId").asInt();
        for (Map<String, Object> e : store.find(x -> studentId.equals(x.get("studentId")) && "enrolled".equals(x.get("status")))) {
            int otherId = (Integer) e.get("courseId");
            if (otherId == courseId) continue;
            Downstream.Reply r = Downstream.get("課程", services.courses, "/internal/courses/" + otherId);
            if (r.status() == 404) continue;
            if (!r.ok()) throw ApiException.unavailable("課程服務暫時無法使用");
            JsonNode other = r.body();
            if (!other.path("semester").asText().equals(course.path("semester").asText())) continue;
            credits += other.path("credits").asInt();
            if (overlaps(course.path("schedule"), other.path("schedule")))
                throw ApiException.conflict("和 " + other.path("code").asText() + " 的上課時段衝突");
        }
        if (credits > MAX_CREDITS_PER_SEMESTER)
            throw ApiException.unprocessable("同一學期最多修 " + MAX_CREDITS_PER_SEMESTER + " 學分，選這門課後會是 " + credits + " 學分");
    }

    /** 通知服務（系統外的寄信平台）：寄不出去不影響選課結果，只記在 log。 */
    private void notifyEnrolled(String studentId, JsonNode course) {
        // 埋入的錯誤 M10：通知服務（外部）停掉時沒有處理，選課直接回 500（應該照樣成功）
        if (faults.on("M10")) {
            Downstream.Reply r;
            try {
                r = Downstream.post("通知", services.notifier, "/api/notifications", Map.of(
                    "to", studentId, "subject", "選課成功", "message", "已選修 " + course.path("code").asText()));
            } catch (ApiException e) {
                throw new IllegalStateException("通知服務連不上", e);
            }
            if (!r.ok()) throw new IllegalStateException("通知服務回 " + r.status());
            return;
        }

        try {
            Downstream.Reply r = Downstream.post("通知", services.notifier, "/api/notifications", Map.of(
                    "to", studentId,
                    "subject", "選課成功",
                    "message", "已選修 " + course.path("code").asText() + " " + course.path("title").asText()));
            if (!r.ok()) LOG.warn("選課通知沒有寄出：通知服務回 {}", r.status());
        } catch (ApiException e) {
            LOG.warn("選課通知沒有寄出：{}", e.getMessage());
        }
    }

    private static boolean overlaps(JsonNode a, JsonNode b) {
        for (JsonNode x : a)
            for (JsonNode y : b)
                if (x.path("weekday").asText().equals(y.path("weekday").asText())
                        && x.path("startPeriod").asInt() <= y.path("endPeriod").asInt()
                        && y.path("startPeriod").asInt() <= x.path("endPeriod").asInt()) return true;
        return false;
    }
}
