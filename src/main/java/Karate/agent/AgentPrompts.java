package Karate.agent;

import Prompts.PromptLibrary;

/** Agent 的 system message 都在 prompts/agentprompt/，每個位置一個檔案；改文字不用重新編譯。 */
public final class AgentPrompts {

    private static final String DIR = "agentprompt/";

    public static final String AGENT1_DESIGN = "agent1_param_design";
    public static final String AGENT2_SYNTAX = "agent2_judge_syntax";
    public static final String AGENT2_PARAM = "agent2_judge_param";
    public static final String AGENT2_MERGED = "agent2_judge_merged";
    public static final String AGENT3_SKELETON = "agent3_repair_skeleton";
    public static final String AGENT3_PARAM = "agent3_repair_param";
    public static final String AGENT3_MERGED = "agent3_repair_merged";
    public static final String AGENT4_VERIFY = "agent4_verify";
    /** B 線：提出參數之間的大小關係（③），程式檢查欄位和型別後再用真實請求確認 */
    public static final String AGENT1_DEPENDENCY = "agent1_dependency";
    /** 微服務：使用者沒有 SDG 時，讀專案程式提出服務之間的相依，程式檢查後才收 */
    public static final String SDG_GENERATE = "sdg_generate";

    private AgentPrompts() {}

    public static String system(String name) {
        return PromptLibrary.get(DIR + name);
    }

    /** @param hasGraph 有 ODG 才加上 findDependencies，沒有的時候 Agent 看到的內容不變 */
    public static String agent1System(boolean hasGraph) {
        String main = PromptLibrary.get(DIR + AGENT1_DESIGN, "main");
        return hasGraph ? main + PromptLibrary.get(DIR + AGENT1_DESIGN, "odg") : main;
    }

    public static String request(String name, String section, Object... nameValues) {
        return PromptLibrary.render(DIR + name, section, nameValues);
    }
}
