package micro;

import micro.courses.CoursesApp;
import micro.enrollments.EnrollmentsApp;
import micro.gateway.GatewayApp;
import micro.notifier.NotifierApp;
import micro.students.StudentsApp;
import org.springframework.boot.Banner;
import org.springframework.boot.builder.SpringApplicationBuilder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 啟動選課系統的微服務版。每個服務是獨立的 Spring 應用程式、自己的 port、自己的資料，
 * 服務之間只用 HTTP 呼叫。預設在同一個 JVM 裡全部啟動，方便實驗；
 * 用 --services=students,courses 只啟動其中幾個（例如另外開一個 JVM 跑通知服務，才能單獨停掉它）。
 *
 * <pre>
 * gateway      9100  使用者和 LATGA 從這裡進來
 * students     9101  學生服務
 * courses      9102  課程服務
 * enrollments  9103  選課服務
 * notifier     9104  通知服務（系統外的寄信平台）
 * </pre>
 */
public final class Launcher {

    private record Service(String name, Class<?> app, int port) {}

    private static final List<Service> ALL = List.of(
            new Service("students", StudentsApp.class, 9101),
            new Service("courses", CoursesApp.class, 9102),
            new Service("enrollments", EnrollmentsApp.class, 9103),
            new Service("notifier", NotifierApp.class, 9104),
            new Service("gateway", GatewayApp.class, 9100));

    private Launcher() {}

    public static void main(String[] args) {
        List<String> wanted = null;
        List<String> rest = new ArrayList<>();
        for (String a : args) {
            if (a.startsWith("--services=")) wanted = Arrays.asList(a.substring("--services=".length()).split(","));
            else rest.add(a);
        }
        for (Service s : ALL) {
            if (wanted != null && !wanted.contains(s.name)) continue;
            Map<String, Object> props = new LinkedHashMap<>();
            props.put("server.port", s.port);
            props.put("micro.service", s.name);
            props.put("spring.application.name", "course-micro-" + s.name);
            props.put("spring.web.resources.static-locations", "classpath:/static/" + s.name + "/");
            props.put("spring.jmx.enabled", false);
            props.put("faults", "");
            for (Service t : ALL) props.put("micro.url." + t.name, "http://localhost:" + t.port);
            new SpringApplicationBuilder(s.app)
                    .bannerMode(Banner.Mode.OFF)
                    .properties(props)
                    .run(withoutPort(rest, s.name));
        }
        System.out.println("選課系統微服務版已啟動" + (wanted == null ? "（全部）" : wanted));
    }

    /** --students.server.port=9201 這種只給一個服務的參數，轉成 --server.port=9201 給它。 */
    private static String[] withoutPort(List<String> args, String service) {
        List<String> out = new ArrayList<>();
        for (String a : args) {
            if (a.startsWith("--" + service + ".")) out.add("--" + a.substring(service.length() + 3));
            else if (!a.startsWith("--server.port") && !a.matches("^--(students|courses|enrollments|notifier|gateway)\\..*")) out.add(a);
        }
        return out.toArray(String[]::new);
    }
}
