package micro.gateway;

import micro.common.Faults;
import micro.common.Services;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Import;

/** gateway：使用者只看得到這一個位址，依路徑轉送到學生、課程、選課服務。 */
@SpringBootApplication(scanBasePackages = {"micro.gateway"})
@Import({Services.class, Faults.class})
public class GatewayApp {
}
