package micro.enrollments;

import org.springframework.boot.autoconfigure.SpringBootApplication;

/** 選課服務：/api/courses/{courseId}/enrollments。選課時呼叫課程服務、學生服務和通知服務。 */
@SpringBootApplication(scanBasePackages = {"micro.enrollments", "micro.common"})
public class EnrollmentsApp {
}
