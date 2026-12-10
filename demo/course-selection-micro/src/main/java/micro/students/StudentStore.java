package micro.students;

import micro.common.ApiException;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 學生服務自己的資料，只放在記憶體，重新啟動就回到初始狀態。 */
@Component
public class StudentStore {

    private final Map<String, Map<String, Object>> students = new LinkedHashMap<>();

    public StudentStore() {
        seed("B11000001", "王小明", "ming@example.com", "CS", 3);
        seed("B11000002", "李小華", "hua@example.com", "EE", 2);
        seed("B11000003", "陳大文", "wen@example.com", "ME", 1);
        seed("B11000004", "林美玲", "mei@example.com", "BA", 4);
    }

    private void seed(String id, String name, String email, String department, int grade) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("studentId", id);
        f.put("name", name);
        f.put("email", email);
        f.put("department", department);
        f.put("grade", grade);
        f.put("interests", List.of());
        students.put(id, f);
    }

    public synchronized List<Map<String, Object>> list(String department, Integer grade) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> s : students.values()) {
            if (department != null && !department.equals(s.get("department"))) continue;
            if (grade != null && !grade.equals(s.get("grade"))) continue;
            out.add(new LinkedHashMap<>(s));
        }
        return out;
    }

    public synchronized Map<String, Object> get(String id) {
        Map<String, Object> s = students.get(id);
        if (s == null) throw ApiException.notFound("找不到學生 " + id);
        return new LinkedHashMap<>(s);
    }

    public synchronized Map<String, Object> create(Map<String, Object> fields) {
        String id = (String) fields.get("studentId");
        if (students.containsKey(id)) throw ApiException.conflict("學號 " + id + " 已存在");
        students.put(id, new LinkedHashMap<>(fields));
        return new LinkedHashMap<>(students.get(id));
    }

    public synchronized Map<String, Object> update(String id, Map<String, Object> fields) {
        get(id);
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("studentId", id);
        s.putAll(fields);
        students.put(id, s);
        return new LinkedHashMap<>(s);
    }

    public synchronized void delete(String id) {
        get(id);
        students.remove(id);
    }
}
