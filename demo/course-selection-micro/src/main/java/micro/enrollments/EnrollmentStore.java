package micro.enrollments;

import micro.common.ApiException;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Predicate;

/** 選課服務自己的資料：只存 courseId 和 studentId，課程和學生的內容在別的服務。 */
@Component
public class EnrollmentStore {

    private final Map<Integer, Map<String, Object>> enrollments = new LinkedHashMap<>();
    private int nextId = 1;

    public EnrollmentStore() {
        add(1, "B11000001", null, "00000000-0000-0000-0000-000000000001");
        add(2, "B11000002", null, "00000000-0000-0000-0000-000000000002");
    }

    public synchronized List<Map<String, Object>> find(Predicate<Map<String, Object>> keep) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> e : enrollments.values()) if (keep.test(e)) out.add(new LinkedHashMap<>(e));
        return out;
    }

    public synchronized Map<String, Object> get(int courseId, int enrollmentId) {
        Map<String, Object> e = enrollments.get(enrollmentId);
        if (e == null || !Objects.equals(e.get("courseId"), courseId))
            throw ApiException.notFound("課程 " + courseId + " 沒有選課紀錄 " + enrollmentId);
        return new LinkedHashMap<>(e);
    }

    /** 每門課修課中的人數，key 是 courseId。 */
    public synchronized Map<Integer, Integer> activeCounts() {
        Map<Integer, Integer> out = new TreeMap<>();
        for (Map<String, Object> e : enrollments.values())
            if ("enrolled".equals(e.get("status"))) out.merge((Integer) e.get("courseId"), 1, Integer::sum);
        return out;
    }

    public synchronized int activeCount(int courseId) {
        return activeCounts().getOrDefault(courseId, 0);
    }

    /**
     * 選課。重複選課、額滿在這裡檢查（同一個鎖裡，避免兩個請求同時搶最後一個名額）；
     * 學分和時段衝突要用到其他課程的資料，由 controller 先向課程服務查好再呼叫這裡。
     */
    public synchronized Map<String, Object> enroll(int courseId, int capacity, String studentId, String note, String requestId) {
        checkDuplicateAndCapacity(courseId, capacity, studentId);
        return add(courseId, studentId, note, requestId);
    }

    /** 重複選課、額滿回 409。選課前先查一次（和單體版的檢查順序一樣），寫入時在鎖裡再查一次。 */
    public synchronized void checkDuplicateAndCapacity(int courseId, int capacity, String studentId) {
        boolean already = enrollments.values().stream().anyMatch(e -> studentId.equals(e.get("studentId"))
                && Objects.equals(e.get("courseId"), courseId) && "enrolled".equals(e.get("status")));
        if (already) throw ApiException.conflict("學生 " + studentId + " 已經選了這門課");
        if (activeCount(courseId) >= capacity) throw ApiException.conflict("課程已額滿");
    }

    private Map<String, Object> add(int courseId, String studentId, String note, String requestId) {
        int id = nextId++;
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("enrollmentId", id);
        e.put("courseId", courseId);
        e.put("studentId", studentId);
        e.put("status", "enrolled");
        e.put("score", null);
        if (note != null) e.put("note", note);
        e.put("requestId", requestId);
        enrollments.put(id, e);
        return new LinkedHashMap<>(e);
    }

    public synchronized Map<String, Object> update(int courseId, int enrollmentId, String status, Double score) {
        Map<String, Object> e = enrollments.get((Integer) get(courseId, enrollmentId).get("enrollmentId"));
        if ("dropped".equals(e.get("status"))) throw ApiException.conflict("已經退選的紀錄不能修改");
        e.put("status", status);
        e.put("score", score);
        return new LinkedHashMap<>(e);
    }

    public synchronized void drop(int courseId, int enrollmentId) {
        Map<String, Object> e = enrollments.get((Integer) get(courseId, enrollmentId).get("enrollmentId"));
        if ("dropped".equals(e.get("status"))) throw ApiException.conflict("已經退選了");
        e.put("status", "dropped");
    }

    public synchronized int removeCourse(int courseId) {
        int before = enrollments.size();
        enrollments.values().removeIf(e -> Objects.equals(e.get("courseId"), courseId));
        return before - enrollments.size();
    }
}
