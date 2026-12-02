package Start.Common;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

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
}
