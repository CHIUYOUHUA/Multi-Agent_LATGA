package SwaggerEditor;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;
import org.springframework.context.annotation.Bean;

/**
 * 註冊 Swagger 互動修復的 WebSocket 端點。
 *
 * 端點：ws://your-host/ws/swagger-repair
 *
 * 前端連線範例：
 *   const ws = new WebSocket("ws://localhost:8080/ws/swagger-repair");
 *
 * 重要設定：
 *   - maxTextMessageBufferSize 調大至 10 MB，避免大型 Swagger 被截斷關閉
 *   - maxSessionIdleTimeout 設為 10 分鐘，LLM 回應慢時不會逾時斷線
 */
@Configuration
@EnableWebSocket
public class SwaggerRepairWebSocketConfig implements WebSocketConfigurer {

    @Autowired
    private SwaggerRepairWebSocketHandler swaggerRepairHandler;

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry
                .addHandler(swaggerRepairHandler, "/ws/swagger-repair")
                .setAllowedOrigins("*");  // 開發用；production 請改成你的前端 domain
    }

    /**
     * 調大 WebSocket message buffer 和 idle timeout。
     * 預設 buffer 只有 8 KB，大型 Swagger 一送就超過導致連線被關閉。
     */
    @Bean
    public ServletServerContainerFactoryBean createWebSocketContainer() {
        ServletServerContainerFactoryBean container = new ServletServerContainerFactoryBean();
        container.setMaxTextMessageBufferSize(10 * 1024 * 1024);   // 10 MB
        container.setMaxBinaryMessageBufferSize(10 * 1024 * 1024); // 10 MB
        container.setMaxSessionIdleTimeout(10 * 60 * 1000L);       // 10 分鐘
        container.setAsyncSendTimeout(30 * 1000L);                  // 30 秒送出逾時
        return container;
    }
}