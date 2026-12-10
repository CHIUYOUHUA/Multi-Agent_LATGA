package micro.enrollments;

import micro.common.ApiException;
import micro.common.Check;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 給學生服務、課程服務用的內部端點。不經過 gateway，也不在公開的 Swagger。 */
@RestController
public class EnrollmentInternalController {

    private final EnrollmentStore store;

    public EnrollmentInternalController(EnrollmentStore store) {
        this.store = store;
    }

    /** 學生服務刪除學生前用：這個學生有沒有修課中的課。 */
    @GetMapping("/internal/enrollments")
    public Map<String, Object> find(@RequestParam(required = false) String studentId,
                                    @RequestParam(required = false) String courseId,
                                    @RequestParam(required = false) String status) {
        Integer c = courseId == null ? null : Check.id(courseId, "courseId");
        List<Map<String, Object>> rows = store.find(e -> (studentId == null || studentId.equals(e.get("studentId")))
                && (c == null || Objects.equals(c, e.get("courseId")))
                && (status == null || status.equals(e.get("status"))));
        return Map.of("total", rows.size(), "items", rows);
    }

    /** 課程服務用：每門課修課中的人數。 */
    @GetMapping("/internal/enrollments/active-counts")
    public Map<Integer, Integer> activeCounts() {
        return store.activeCounts();
    }

    /** 課程服務刪除課程後用：清掉這門課的紀錄。 */
    @DeleteMapping("/internal/enrollments")
    public Map<String, Object> removeCourse(@RequestParam(required = false) String courseId) {
        if (courseId == null) throw ApiException.badRequest("courseId 是必填");
        return Map.of("removed", store.removeCourse(Check.id(courseId, "courseId")));
    }
}
