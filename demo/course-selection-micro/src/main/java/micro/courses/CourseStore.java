package micro.courses;

import micro.common.ApiException;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 課程服務自己的資料，只放在記憶體。已選人數不在這裡，要問選課服務。 */
@Component
public class CourseStore {

    private final Map<Integer, Map<String, Object>> courses = new LinkedHashMap<>();
    private int nextId = 1;

    public CourseStore() {
        seed("CS101", "程式設計", 3, 60, 0, "114-1", "MON", 1, 3);
        seed("EE201", "電路學", 3, 50, 1200, "114-1", "TUE", 2, 4);
        seed("ME110", "工程圖學", 2, 40, 800, "114-1", "WED", 5, 6);
        seed("BA120", "會計學", 3, 2, 0, "114-1", "THU", 3, 4);
        seed("CS305", "軟體測試", 3, 30, 500, "114-2", "FRI", 6, 8);
    }

    private void seed(String code, String title, int credits, int capacity, double fee, String semester,
                      String weekday, int start, int end) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("code", code);
        f.put("title", title);
        f.put("credits", credits);
        f.put("capacity", capacity);
        f.put("fee", fee);
        f.put("semester", semester);
        f.put("schedule", List.of(Map.of("weekday", weekday, "startPeriod", start, "endPeriod", end)));
        f.put("startDate", semester.endsWith("-1") ? "2025-09-01" : "2026-02-16");
        f.put("endDate", semester.endsWith("-1") ? "2026-01-16" : "2026-06-26");
        create(f);
    }

    public synchronized List<Map<String, Object>> list(String semester, String keyword, Integer minCredits, Integer maxCredits) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> c : courses.values()) {
            if (semester != null && !semester.equals(c.get("semester"))) continue;
            if (keyword != null && !String.valueOf(c.get("title")).contains(keyword) && !String.valueOf(c.get("code")).contains(keyword)) continue;
            int credits = (Integer) c.get("credits");
            if (minCredits != null && credits < minCredits) continue;
            if (maxCredits != null && credits > maxCredits) continue;
            out.add(new LinkedHashMap<>(c));
        }
        return out;
    }

    public synchronized Map<String, Object> get(int id) {
        Map<String, Object> c = courses.get(id);
        if (c == null) throw ApiException.notFound("找不到課程 " + id);
        return new LinkedHashMap<>(c);
    }

    public synchronized Map<String, Object> create(Map<String, Object> fields) {
        requireUniqueCode((String) fields.get("code"), null);
        int id = nextId++;
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("courseId", id);
        c.putAll(fields);
        courses.put(id, c);
        return new LinkedHashMap<>(c);
    }

    public synchronized Map<String, Object> update(int id, Map<String, Object> fields) {
        get(id);
        requireUniqueCode((String) fields.get("code"), id);
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("courseId", id);
        c.putAll(fields);
        courses.put(id, c);
        return new LinkedHashMap<>(c);
    }

    public synchronized void delete(int id) {
        get(id);
        courses.remove(id);
    }

    private void requireUniqueCode(String code, Integer self) {
        for (Map<String, Object> c : courses.values())
            if (code.equals(c.get("code")) && !Objects.equals(c.get("courseId"), self))
                throw ApiException.conflict("課程代碼 " + code + " 已存在");
    }
}
