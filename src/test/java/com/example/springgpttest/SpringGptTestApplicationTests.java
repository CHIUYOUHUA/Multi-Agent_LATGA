package com.example.springgpttest;

import Karate.KarateGeneratorGPT;
import Start.LATGAexecutor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/** Spring 啟動得起來、LangChain4j 和 Spring AI / Karate 的相依沒有衝突。不會呼叫 LLM。 */
@SpringBootTest(classes = LATGAexecutor.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SpringGptTestApplicationTests {

    @Autowired
    KarateGeneratorGPT generator;

    @Autowired(required = false)
    dev.langchain4j.model.chat.ChatModel agentChatModel;

    @Test
    void contextLoads() {
        assertNotNull(generator);
        assertNotNull(agentChatModel, "application.properties 有金鑰時 Agent 模型要建立成功");
    }

}
