package Karate.agent;

/** 參數 Agent 的 LangChain4j 介面；實作由 AiServices 產生，工具在 ParamTools，system message 在 prompts/agentprompt/。 */
public interface ParamAssistant {

    String design(String request);
}
