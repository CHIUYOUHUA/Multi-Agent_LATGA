package micro.common;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 其他服務的位址，由 Launcher 設定，也可以在啟動時用 --micro.url.students=... 改。 */
@Component
public class Services {

    public final String name;
    public final String students;
    public final String courses;
    public final String enrollments;
    public final String notifier;

    public Services(@Value("${micro.service}") String name,
                    @Value("${micro.url.students}") String students,
                    @Value("${micro.url.courses}") String courses,
                    @Value("${micro.url.enrollments}") String enrollments,
                    @Value("${micro.url.notifier}") String notifier) {
        this.name = name;
        this.students = students;
        this.courses = courses;
        this.enrollments = enrollments;
        this.notifier = notifier;
    }
}
