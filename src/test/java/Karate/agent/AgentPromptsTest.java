package Karate.agent;

import Start.Common.ChatModelSelectorConfig;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** System message 寫的工具要真實存在，程式有的工具也都要寫出來，兩邊不能各說各話。 */
class AgentPromptsTest {

    private static final Pattern LISTED_TOOL = Pattern.compile("(?m)^- (\\w+)：");
    /** 看起來像工具名稱的字：小寫開頭、中間有大寫。文字裡提到的工具也要真實存在 */
    private static final Pattern MENTIONED = Pattern.compile("\\b[a-z]+(?:[A-Z][a-z]+)+\\b");

    /** 工具的參數名稱，不是工具 */
    private static final Set<String> TOOL_ARGUMENTS = Set.of("proposedValue");

    private static Set<String> tools(Class<?>... types) {
        Set<String> out = new TreeSet<>();
        for (Class<?> type : types)
            for (Method m : type.getDeclaredMethods())
                if (m.isAnnotationPresent(Tool.class)) out.add(m.getName());
        return out;
    }

    /** 只看【可用工具】段落：其他段落的條列（例如 - POSITIVE：）不是工具。 */
    private static Set<String> listed(String prompt) {
        Set<String> out = new TreeSet<>();
        for (String section : prompt.split("(?=【)")) {
            if (!section.startsWith("【可用工具")) continue;
            Matcher m = LISTED_TOOL.matcher(section);
            while (m.find()) out.add(m.group(1));
        }
        return out;
    }

    private static void assertToolsMatch(String prompt, Set<String> real) {
        assertEquals(real, listed(prompt), "【可用工具】要和 @Tool 一致：\n" + prompt);
        Matcher m = MENTIONED.matcher(prompt);
        while (m.find())
            assertTrue(real.contains(m.group()) || TOOL_ARGUMENTS.contains(m.group()), "提到不存在的工具 " + m.group() + "：\n" + prompt);
    }

    @Test
    void everyAgentListsExactlyTheToolsItHas() {
        Set<String> agent1 = tools(ParamTools.class);
        assertToolsMatch(AgentPrompts.agent1System(false), agent1);
        Set<String> withGraph = new TreeSet<>(agent1);
        withGraph.addAll(tools(ParamGraphTools.class));
        assertToolsMatch(AgentPrompts.agent1System(true), withGraph);

        for (String noTools : List.of(AgentPrompts.AGENT2_SYNTAX, AgentPrompts.AGENT4_VERIFY)) {
            assertToolsMatch(AgentPrompts.system(noTools), Set.of());
            assertTrue(AgentPrompts.system(noTools).contains("【可用工具】"), noTools);
        }

        assertToolsMatch(AgentPrompts.system(AgentPrompts.AGENT2_PARAM), tools(EndpointSpecTool.class));
        assertToolsMatch(AgentPrompts.system(AgentPrompts.AGENT2_MERGED), tools(EndpointSpecTool.class));
        assertToolsMatch(AgentPrompts.system(AgentPrompts.AGENT3_SKELETON), tools(ScriptRepairTools.class));
        assertToolsMatch(AgentPrompts.system(AgentPrompts.AGENT3_PARAM), tools(ParamRepairTools.class));
        assertToolsMatch(AgentPrompts.system(AgentPrompts.AGENT3_MERGED), tools(MergedRepairTools.class));
    }

    @Test
    void toolsDoNotCallAnotherLlm() {
        assertFalse(tools(ParamTools.class).contains("generateByLlm"));
        assertFalse(tools(ScriptRepairTools.class).contains("llmRepairScenario"));
        for (Class<?> type : List.of(ParamTools.class, ParamRepairTools.class, ScriptRepairTools.class, MergedRepairTools.class, EndpointSpecTool.class, ParamGraphTools.class))
            for (var f : type.getDeclaredFields())
                assertFalse(ChatModel.class.isAssignableFrom(f.getType()), type.getSimpleName() + " 不能自己拿模型：" + f.getName());
    }

    @Test
    void noAgentPromptIsLeftInTheCode() throws Exception {
        List<Path> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path p : files.filter(f -> f.toString().endsWith(".java")).toList())
                if (Files.readString(p, StandardCharsets.UTF_8).contains("@SystemMessage")) offenders.add(p);
        }
        assertEquals(List.of(), offenders, "Agent 的 prompt 要放在 prompts/agentprompt/");
    }

    /** Spring AI 的 base-url 不含 /v1，LangChain4j 要含；共用設定時要指到同一個位置。 */
    @Test
    void localServerIsReachedWithOrWithoutV1() throws Exception {
        assertEquals("http://h:1/v1", ChatModelSelectorConfig.langChain4jBaseUrl("http://h:1"));
        assertEquals("http://h:1/v1", ChatModelSelectorConfig.langChain4jBaseUrl("http://h:1/"));
        assertEquals("http://h:1/v1", ChatModelSelectorConfig.langChain4jBaseUrl("http://h:1/v1"));

        List<String> paths = new ArrayList<>();
        List<String> auth = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            paths.add(x.getRequestURI().getPath());
            auth.add(String.valueOf(x.getRequestHeaders().getFirst("Authorization")));
            byte[] b = ("{\"id\":\"1\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"m\",\"choices\":[{\"index\":0,"
                    + "\"message\":{\"role\":\"assistant\",\"content\":\"地端回應\"},\"finish_reason\":\"stop\"}]}").getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().add("Content-Type", "application/json");
            x.sendResponseHeaders(200, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        server.start();
        try {
            ChatModel model = new ChatModelSelectorConfig().agentChatModel("openai", "", "local-model",
                    "http://127.0.0.1:" + server.getAddress().getPort(), "", "unused", 0.2, 5);
            assertEquals("地端回應", model.chat("hi"));
            assertEquals(List.of("/v1/chat/completions"), paths);
            assertEquals("Bearer not-needed", auth.get(0), "地端不需要金鑰也要能建立模型");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void graphToolIsOnlyDescribedWhenThereIsAGraph() {
        assertFalse(AgentPrompts.agent1System(false).contains("findDependencies"));
        assertFalse(AgentPrompts.agent1System(false).contains("ODG"));
        assertTrue(AgentPrompts.agent1System(true).contains("findDependencies"));
    }
}
