package micro.courses;

import micro.common.Check;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 給選課服務用的內部端點：課程原始資料，不含已選人數。不經過 gateway，也不在公開的 Swagger。 */
@RestController
public class CourseInternalController {

    private final CourseStore store;

    public CourseInternalController(CourseStore store) {
        this.store = store;
    }

    @GetMapping("/internal/courses/{courseId}")
    public Map<String, Object> get(@PathVariable String courseId) {
        return store.get(Check.id(courseId, "courseId"));
    }
}
