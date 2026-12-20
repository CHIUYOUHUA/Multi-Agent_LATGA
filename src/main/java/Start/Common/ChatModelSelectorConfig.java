package Start.Common;

import dev.langchain4j.model.anthropic.AnthropicChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import java.time.Duration;

/**
 * 全局 ChatModel 選擇器
 * 只在這個檔案控制要用 OpenAI 或 Claude
 */
@Configuration
public class ChatModelSelectorConfig {

    @Bean
    @Primary
    public ChatModel chatModel(
            @Qualifier("openAiChatModel") ChatModel openAiChatModel,
            @Qualifier("anthropicChatModel") ChatModel anthropicChatModel,
            @Value("${llm.api:openai}") String llmApi,
            @Value("${spring.ai.openai.enabled:true}") boolean openAiEnabled,
            @Value("${spring.ai.anthropic.enabled:false}") boolean claudeEnabled
    ) {

        if ("claude".equalsIgnoreCase(llmApi) && claudeEnabled) {
            System.out.println("[LLM] 使用 Claude (Anthropic)");
            return anthropicChatModel;
        } else if (openAiEnabled) {
            System.out.println("[LLM] 使用 OpenAI");
            return openAiChatModel;
        } else {
            throw new IllegalStateException(
                    "沒有任何可用的 ChatModel，請檢查 application.properties"
            );
        }
    }

    /**
     * spring.ai.openai.base-url 是 Spring AI 的寫法，不含 /v1（Spring AI 自己會加）；LangChain4j 要含 /v1。
     * 兩邊共用同一個設定，所以這裡補上，地端模型只要設一次。
     */
    public static String langChain4jBaseUrl(String baseUrl) {
        String url = baseUrl.trim().replaceAll("/+$", "");
        return url.endsWith("/v1") ? url : url + "/v1";
    }

    /**
     * Agent 用的模型（LangChain4j）。和上面的 ChatModel 共用同一組 llm.api 與金鑰設定，
     * 所以切換 OpenAI / Claude 一樣只要改 application.properties。
     * 建立失敗（例如沒填金鑰）回傳 null：Agent 會退回純程式產生參數，流程不中斷。
     */
    @Bean
    public dev.langchain4j.model.chat.ChatModel agentChatModel(
            @Value("${llm.api:openai}") String llmApi,
            @Value("${spring.ai.openai.api-key:}") String openAiKey,
            @Value("${spring.ai.openai.chat.options.model:gpt-4.1-mini}") String openAiModel,
            @Value("${spring.ai.openai.base-url:}") String openAiBaseUrl,
            @Value("${spring.ai.anthropic.api-key:}") String anthropicKey,
            @Value("${spring.ai.anthropic.chat.options.model:claude-sonnet-4-5}") String anthropicModel,
            @Value("${agent.temperature:0.2}") double temperature,
            @Value("${agent.timeout-seconds:120}") int timeoutSeconds
    ) {
        Duration timeout = Duration.ofSeconds(timeoutSeconds);
        try {
            if ("claude".equalsIgnoreCase(llmApi)) {
                System.out.println("[Agent LLM] LangChain4j 使用 Claude：" + anthropicModel);
                // 比較新的 Claude 模型不接受 temperature：agent.temperature 設成負數就不送
                var claude = AnthropicChatModel.builder()
                        .apiKey(anthropicKey)
                        .modelName(anthropicModel)
                        .maxTokens(4096)
                        .timeout(timeout);
                if (temperature >= 0) claude.temperature(temperature);
                return claude.build();
            }
            System.out.println("[Agent LLM] LangChain4j 使用 OpenAI：" + openAiModel);
            OpenAiChatModel.OpenAiChatModelBuilder builder = OpenAiChatModel.builder()
                    // 地端服務通常不檢查金鑰，但套件要求不能是空的
                    .apiKey(openAiKey.isBlank() && !openAiBaseUrl.isBlank() ? "not-needed" : openAiKey)
                    .modelName(openAiModel)
                    .timeout(timeout);
            if (temperature >= 0) builder.temperature(temperature);
            if (!openAiBaseUrl.isBlank()) builder.baseUrl(langChain4jBaseUrl(openAiBaseUrl));
            return builder.build();
        } catch (RuntimeException e) {
            System.out.println("[Agent LLM] 無法建立 Agent 模型，參數 Agent 將只用程式產生：" + e.getMessage());
            return null;
        }
    }
}
