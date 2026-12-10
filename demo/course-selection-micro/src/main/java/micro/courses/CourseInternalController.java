package micro.courses;

import micro.common.Check;
import micro.common.Faults;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 給選課服務用的內部端點：課程原始資料，不含已選人數。不經過 gateway，也不在公開的 Swagger。 */
@RestController
public class CourseInternalController {

    private final CourseStore store;
    private final Faults faults;

    public CourseInternalController(CourseStore store, Faults faults) {
        this.store = store;
        this.faults = faults;
    }

    @GetMapping("/internal/courses/{courseId}")
    public Map<String, Object> get(@PathVariable String courseId) {
        Map<String, Object> c = store.get(Check.id(courseId, "courseId"));
        // 埋入的錯誤 M04（合約不一致）：課程服務把 capacity 改名成 maxStudents，沒有通知選課服務；
        // 選課服務讀不到人數上限（變成 0），每門課都被當成額滿
        if (faults.on("M04")) c.put("maxStudents", c.remove("capacity"));
        return c;
    }
}
