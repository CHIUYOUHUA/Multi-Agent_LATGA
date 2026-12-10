package micro.students;

import org.springframework.boot.autoconfigure.SpringBootApplication;

/** 學生服務：/api/students。刪除學生時會問選課服務。 */
@SpringBootApplication(scanBasePackages = {"micro.students", "micro.common"})
public class StudentsApp {
}
