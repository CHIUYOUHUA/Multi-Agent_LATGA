package micro.common;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 每個服務自己的 /api/health。gateway 不用這個，它會檢查全部的服務。 */
@RestController
public class HealthController {

    private final Services services;

    public HealthController(Services services) {
        this.services = services;
    }

    @GetMapping("/api/health")
    public Map<String, Object> health() {
        return Map.of("status", "UP", "service", services.name);
    }
}
