package micro.courses;

import org.springframework.boot.autoconfigure.SpringBootApplication;

/** 課程服務：/api/courses、/api/courses/{courseId}。已選人數和刪除課程時會問選課服務。 */
@SpringBootApplication(scanBasePackages = {"micro.courses", "micro.common"})
public class CoursesApp {
}
