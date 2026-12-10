package micro.notifier;

import com.fasterxml.jackson.databind.JsonNode;
import micro.common.Check;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 通知服務：假裝是系統外的寄信平台（選課系統的「對外呼叫」）。
 * 在本機執行，實驗時可以單獨停掉或變慢，用來測試外部服務出問題時選課系統的反應。
 * 它不屬於選課系統，所以不給 LATGA 它的 Swagger。
 */
@SpringBootApplication(scanBasePackages = {"micro.notifier", "micro.common"})
public class NotifierApp {

    @RestController
    @RequestMapping("/api/notifications")
    public static class NotificationController {

        private final List<Map<String, Object>> sent = new ArrayList<>();

        @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
        @ResponseStatus(HttpStatus.ACCEPTED)
        public synchronized Map<String, Object> send(@RequestBody(required = false) String body) {
            JsonNode b = Check.object(body);
            Check.onlyFields(b, "通知", Set.of("to", "subject", "message"));
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("id", sent.size() + 1);
            n.put("to", Check.text(b, "to", true, 1, 100));
            n.put("subject", Check.text(b, "subject", true, 1, 100));
            n.put("message", Check.text(b, "message", true, 1, 1000));
            n.put("status", "queued");
            sent.add(n);
            return n;
        }

        @GetMapping
        public synchronized Map<String, Object> list() {
            return Map.of("total", sent.size(), "items", new ArrayList<>(sent));
        }
    }
}
