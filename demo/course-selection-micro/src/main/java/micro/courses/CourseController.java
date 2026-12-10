package micro.courses;

import com.fasterxml.jackson.databind.JsonNode;
import micro.common.ApiException;
import micro.common.Check;
import micro.common.Downstream;
import micro.common.Services;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/courses")
public class CourseController {

    private static final Pattern CODE = Pattern.compile("^[A-Z]{2,4}\\d{3}$");
    static final Pattern SEMESTER = Pattern.compile("^\\d{3}-[12]$");
    private static final Set<String> WEEKDAYS = Set.of("MON", "TUE", "WED", "THU", "FRI");
    private static final Set<String> FIELDS = Set.of("code", "title", "credits", "capacity", "fee", "semester", "schedule", "startDate", "endDate");
    private static final double MAX_FEE = 20000;

    private final CourseStore store;
    private final Services services;

    public CourseController(CourseStore store, Services services) {
        this.store = store;
        this.services = services;
    }

    @GetMapping
    public Map<String, Object> list(@RequestParam(required = false) String semester,
                                    @RequestParam(required = false) String keyword,
                                    @RequestParam(required = false) String minCredits,
                                    @RequestParam(required = false) String maxCredits) {
        if (semester != null) Check.matches(semester, "semester", SEMESTER);
        String k = Check.queryText(keyword, "keyword", 50);
        Integer min = Check.queryInt(minCredits, "minCredits", 1, 4);
        Integer max = Check.queryInt(maxCredits, "maxCredits", 1, 4);
        if (min != null && max != null && min > max) throw ApiException.badRequest("minCredits 不能大於 maxCredits");
        List<Map<String, Object>> rows = store.list(semester, k, min, max);
        Map<Integer, Integer> counts = activeCounts();
        for (Map<String, Object> c : rows) c.put("enrolled", counts.getOrDefault((Integer) c.get("courseId"), 0));
        return Map.of("total", rows.size(), "items", rows);
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@RequestBody(required = false) String body) {
        Map<String, Object> c = store.create(fields(Check.object(body)));
        c.put("enrolled", 0);
        return c;
    }

    @GetMapping("/{courseId}")
    public Map<String, Object> get(@PathVariable String courseId) {
        Map<String, Object> c = store.get(Check.id(courseId, "courseId"));
        c.put("enrolled", activeCounts().getOrDefault((Integer) c.get("courseId"), 0));
        return c;
    }

    @PutMapping(value = "/{courseId}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> update(@PathVariable String courseId, @RequestBody(required = false) String body) {
        int id = Check.id(courseId, "courseId");
        Map<String, Object> f = fields(Check.object(body));
        store.get(id);
        int active = activeCounts().getOrDefault(id, 0);
        if ((Integer) f.get("capacity") < active)
            throw ApiException.conflict("已經有 " + active + " 人選課，容納人數不能比這個少");
        Map<String, Object> c = store.update(id, f);
        c.put("enrolled", active);
        return c;
    }

    @DeleteMapping("/{courseId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String courseId) {
        int id = Check.id(courseId, "courseId");
        store.get(id);
        if (activeCounts().getOrDefault(id, 0) > 0) throw ApiException.conflict("課程 " + id + " 還有人選課，要先退選");
        store.delete(id);
        // 跨服務：課程刪掉後，選課服務裡這門課的紀錄（都已經退選）一起清掉
        Downstream.Reply r = Downstream.delete("選課", services.enrollments, "/internal/enrollments?courseId=" + id);
        if (!r.ok()) throw ApiException.unavailable("選課服務暫時無法使用");
    }

    /** 跨服務：每門課修課中（enrolled）的人數，選課資料在選課服務。 */
    private Map<Integer, Integer> activeCounts() {
        Downstream.Reply r = Downstream.get("選課", services.enrollments, "/internal/enrollments/active-counts");
        if (!r.ok()) throw ApiException.unavailable("選課服務暫時無法使用");
        Map<Integer, Integer> out = new HashMap<>();
        r.body().fields().forEachRemaining(e -> out.put(Integer.valueOf(e.getKey()), e.getValue().asInt()));
        return out;
    }

    private Map<String, Object> fields(JsonNode b) {
        Check.onlyFields(b, "課程", FIELDS);
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("code", Check.pattern(b, "code", true, CODE));
        f.put("title", Check.text(b, "title", true, 1, 100));
        f.put("credits", Check.integer(b, "credits", true, 1, 4));
        f.put("capacity", Check.integer(b, "capacity", true, 1, 200));

        Double fee = Check.number(b, "fee", false, 0, MAX_FEE);
        f.put("fee", fee == null ? 0 : fee);

        f.put("semester", Check.pattern(b, "semester", true, SEMESTER));
        f.put("schedule", schedule(b));

        LocalDate start = Check.date(b, "startDate", true);
        LocalDate end = Check.date(b, "endDate", true);
        if (!end.isAfter(start)) throw ApiException.badRequest("endDate 必須晚於 startDate");
        f.put("startDate", start.toString());
        f.put("endDate", end.toString());
        return f;
    }

    private static List<Map<String, Object>> schedule(JsonNode b) {
        JsonNode v = Check.array(b, "schedule", true, 1, 3);
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode slot : v) {
            if (!slot.isObject()) throw ApiException.badRequest("schedule 的元素必須是物件");
            Check.onlyFields(slot, "schedule", Set.of("weekday", "startPeriod", "endPeriod"));
            String weekday = Check.oneOf(slot, "weekday", true, WEEKDAYS);
            int start = Check.integer(slot, "startPeriod", true, 1, 10);
            int end = Check.integer(slot, "endPeriod", true, 1, 10);
            if (end < start) throw ApiException.badRequest("endPeriod 不能小於 startPeriod");
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("weekday", weekday);
            s.put("startPeriod", start);
            s.put("endPeriod", end);
            out.add(s);
        }
        return out;
    }
}
