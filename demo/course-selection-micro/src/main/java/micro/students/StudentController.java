package micro.students;

import com.fasterxml.jackson.databind.JsonNode;
import micro.common.ApiException;
import micro.common.Check;
import micro.common.Downstream;
import micro.common.Faults;
import micro.common.Services;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/students")
public class StudentController {

    static final Pattern STUDENT_ID = Pattern.compile("^[A-Z]\\d{8}$");
    private static final Pattern PHONE = Pattern.compile("^09\\d{8}$");
    private static final Pattern ZIP = Pattern.compile("^\\d{3,5}$");
    private static final Set<String> DEPARTMENTS = Set.of("CS", "EE", "ME", "BA");
    private static final Set<String> CREATE_FIELDS = Set.of("studentId", "name", "email", "birthDate", "department", "grade", "contact", "interests");
    private static final Set<String> UPDATE_FIELDS = Set.of("name", "email", "birthDate", "department", "grade", "contact", "interests");
    private static final LocalDate EARLIEST_BIRTH = LocalDate.of(1900, 1, 1);
    private static final int MAX_INTERESTS = 5;

    private final StudentStore store;
    private final Services services;
    private final Faults faults;

    public StudentController(StudentStore store, Services services, Faults faults) {
        this.store = store;
        this.services = services;
        this.faults = faults;
    }

    @GetMapping
    public Map<String, Object> list(@RequestParam(required = false) String page,
                                    @RequestParam(required = false) String size,
                                    @RequestParam(required = false) String department,
                                    @RequestParam(required = false) String grade) {
        int p = page == null ? 1 : Check.queryInt(page, "page", 1, 1000);
        Integer s = Check.queryInt(size, "size", 1, 100);
        if (s == null) s = 20;
        String d = Check.queryEnum(department, "department", DEPARTMENTS);
        Integer g = Check.queryInt(grade, "grade", 1, 4);
        List<Map<String, Object>> rows = store.list(d, g);
        int from = Math.min(Math.max(p - 1, 0) * s, rows.size());
        int to = Math.min(from + s, rows.size());
        return Map.of("page", p, "size", s, "total", rows.size(), "items", rows.subList(from, to));
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@RequestBody(required = false) String body) {
        JsonNode b = Check.object(body);
        Check.onlyFields(b, "學生", CREATE_FIELDS);
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("studentId", Check.pattern(b, "studentId", true, STUDENT_ID));
        f.put("name", Check.text(b, "name", true, 1, 30));
        f.putAll(fields(b));
        return store.create(f);
    }

    @GetMapping("/{studentId}")
    public Map<String, Object> get(@PathVariable String studentId) {
        return store.get(Check.matches(studentId, "studentId", STUDENT_ID));
    }

    @PutMapping(value = "/{studentId}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> update(@PathVariable String studentId, @RequestBody(required = false) String body) {
        String id = Check.matches(studentId, "studentId", STUDENT_ID);
        JsonNode b = Check.object(body);
        Check.onlyFields(b, "學生", UPDATE_FIELDS);
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("name", Check.text(b, "name", true, 1, 30));
        f.putAll(fields(b));
        return store.update(id, f);
    }

    @DeleteMapping("/{studentId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String studentId) {
        String id = Check.matches(studentId, "studentId", STUDENT_ID);
        store.get(id);
        // 埋入的錯誤 M03：刪除前沒有問選課服務，還有修課中的課也刪掉
        if (faults.on("M03")) { store.delete(id); return; }
        // 跨服務：選課紀錄在選課服務，要先問它這個學生還有沒有修課中的課
        Downstream.Reply r = Downstream.get("選課", services.enrollments, "/internal/enrollments?status=enrolled&studentId=" + id);
        if (!r.ok()) throw ApiException.unavailable("選課服務暫時無法使用");
        if (r.body().path("total").asInt() > 0)
            throw ApiException.conflict("學生 " + id + " 還有修課中的課程，要先退選");
        store.delete(id);
    }

    /** POST 和 PUT 共用的欄位（學號和名字各自處理）。 */
    private Map<String, Object> fields(JsonNode b) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("email", Check.email(b, "email", true));

        LocalDate birth = Check.date(b, "birthDate", false);
        if (birth != null) {
            if (birth.isBefore(EARLIEST_BIRTH) || !birth.isBefore(LocalDate.now()))
                throw ApiException.badRequest("birthDate 必須在 1900-01-01 之後、今天之前");
            f.put("birthDate", birth.toString());
        }

        f.put("department", Check.oneOf(b, "department", true, DEPARTMENTS));
        // 埋入的錯誤 M13（單一服務本身的錯）：年級上限寫錯，4 年級被拒絕
        f.put("grade", Check.integer(b, "grade", true, 1, faults.on("M13") ? 3 : 4));

        JsonNode contact = Check.object(b, "contact", false);
        if (contact != null) f.put("contact", contact(contact));
        f.put("interests", interests(b));
        return f;
    }

    private Map<String, Object> contact(JsonNode contact) {
        Check.onlyFields(contact, "contact", Set.of("phone", "address"));
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("phone", Check.pattern(contact, "phone", true, PHONE));
        JsonNode address = contact.get("address");
        if (address != null) {
            if (!address.isObject()) throw ApiException.badRequest("address 必須是物件");
            Check.onlyFields(address, "address", Set.of("city", "zip"));
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("city", Check.text(address, "city", true, 1, 20));
            a.put("zip", Check.pattern(address, "zip", true, ZIP));
            c.put("address", a);
        }
        return c;
    }

    private static List<String> interests(JsonNode b) {
        JsonNode v = Check.array(b, "interests", false, 0, MAX_INTERESTS);
        if (v == null) return List.of();
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (JsonNode t : v) {
            if (!t.isTextual() || t.asText().isBlank() || t.asText().length() > 20)
                throw ApiException.badRequest("interests 的元素必須是 1 到 20 個字的非空白字串");
            if (!seen.add(t.asText())) throw ApiException.badRequest("interests 不能有重複的元素");
            out.add(t.asText());
        }
        return out;
    }
}
