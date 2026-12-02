package Karate.agent;

import Karate.tools.SwaggerSpec;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToIntFunction;
import java.util.regex.Pattern;

/**
 * 偵錯 Agent：找錯已經由程式做完，這裡決定分類和修復建議。
 *   規則表認得就直接判，不問 LLM → 其餘問 LLM，程式檢查回答（分類合法、證據來自輸入）→ 不合格再問一次 → 仍不合格標需人工。
 *   被退回重判時不查規則表（答案會一樣），把用過什麼工具、哪裡還是錯的交給 LLM。
 *
 * 沒有模型時，規則表判不出來的一律標需人工，不會亂猜。
 */
public final class ErrorJudgeAgent {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_ASKS = 2;
    private static final int MAX_TOOL_CALLS = 3;
    private static final int MEMORY_MESSAGES = 12;
    private static final int MIN_EVIDENCE = 8;
    private static final Pattern MIXED_ASSERTION = Pattern.compile("混合|mixed", Pattern.CASE_INSENSITIVE);
    private static final Pattern LOCATION = Pattern.compile("第?\\s*\\d+\\s*(?:行|列)|line\\s*\\d+", Pattern.CASE_INSENSITIVE);
    private static final Pattern NOT_DEFINED = Pattern.compile("[\\w$\\-]+\"?\\s+is not defined");
    private static final Pattern CODE = Pattern.compile("\\b\\d{3}\\b");

    private record Rule(String category, String tool) {}

    private static final Rule SYNTAX_FIX = new Rule("SYNTAX", "fixSyntax");
    private static final Rule SYNTAX_AGENT = new Rule("SYNTAX", null);
    private static final Rule PLACEHOLDER_FIX = new Rule("PLACEHOLDER", "quotePlaceholders");
    private static final Rule STRUCTURE_AGENT = new Rule("STRUCTURE", null);
    private static final Rule PATH_FIX = new Rule("PATH", "fixScenarioPath");
    private static final Rule EXTRA_AUTH_FIX = new Rule("STRUCTURE", "removeExtraAuth");

    /** 問題種類 → 分類和建議工具；這些種類不用判斷。 */
    private static final Map<String, Rule> SYNTAX_RULES = Map.ofEntries(
            Map.entry("拼寫錯誤", SYNTAX_FIX), Map.entry("缺少冒號", SYNTAX_FIX), Map.entry("引號不成對", SYNTAX_FIX),
            Map.entry("雙單引號參數值", SYNTAX_FIX), Map.entry("重複步驟", SYNTAX_FIX), Map.entry("path語法錯誤", SYNTAX_FIX),
            Map.entry("path參數缺少引號", PLACEHOLDER_FIX), Map.entry("參數未加引號", PLACEHOLDER_FIX), Map.entry("缺少角括號", PLACEHOLDER_FIX),
            Map.entry("缺少Examples", STRUCTURE_AGENT), Map.entry("多餘的API Key", EXTRA_AUTH_FIX), Map.entry("多餘的認證Header", EXTRA_AUTH_FIX),
            Map.entry(ScriptFindings.NO_BACKGROUND, new Rule("STRUCTURE", "addBackground")),
            Map.entry("URL不在Swagger中", PATH_FIX),
            Map.entry(ScriptFindings.WRONG_CLASS, new Rule("ASSERTION", null)),
            Map.entry("錯用assert", SYNTAX_AGENT), Map.entry("應該用match", SYNTAX_AGENT), Map.entry("步驟順序錯誤", SYNTAX_AGENT),
            Map.entry("未定義變數", SYNTAX_AGENT), Map.entry("變數命名不合法", SYNTAX_AGENT), Map.entry("空步驟", SYNTAX_AGENT),
            Map.entry("Java語法錯誤", SYNTAX_AGENT), Map.entry("檢測到Java語法", SYNTAX_AGENT));

    public interface Assistant {
        String judge(String failure);
    }

    private interface Asker {
        String ask(String input);
    }

    private final ChatModel model;
    private final SwaggerSpec spec;

    /** @param model LangChain4j 模型；null = 只用規則表 */
    public ErrorJudgeAgent(ChatModel model, SwaggerSpec spec) {
        this.model = model;
        this.spec = spec;
    }

    private Asker asker(String prompt, boolean withSpec) {
        if (model == null) return null;
        return input -> {
            var builder = AiServices.builder(Assistant.class).chatModel(model).systemMessageProvider(memoryId -> AgentPrompts.system(prompt));
            if (withSpec && spec != null)
                builder.tools(new EndpointSpecTool(spec)).chatMemory(MessageWindowChatMemory.withMaxMessages(MEMORY_MESSAGES)).maxSequentialToolsInvocations(MAX_TOOL_CALLS);
            return builder.build().judge(input);
        };
    }

    // ── A 線 ─────────────────────────────────────────────────────────

    public List<Verdict> diagnoseSyntax(List<Failure> failures) {
        List<Verdict> out = new ArrayList<>();
        for (Failure f : failures) {
            Verdict rule = syntaxRule(f);
            out.add(rule != null ? rule : rejudgeSyntax(f));
        }
        return out;
    }

    /** 被退回時用：不查規則表。 */
    public Verdict rejudgeSyntax(Failure f) {
        return askUntilValid(Verdict.Line.SKELETON, f, asker(AgentPrompts.AGENT2_SYNTAX, false));
    }

    private Verdict syntaxRule(Failure f) {
        if (f.wholeScript()) return null;
        String e = f.error() == null ? "" : f.error();
        if (MIXED_ASSERTION.matcher(e).find() || mixedAssertion(f.snippet()))
            return rule(Verdict.Line.SKELETON, f, "ASSERTION", "斷言同時有 4xx 和 5xx，要拆開", e, "拆開「" + f.scenario() + "」的混合斷言", "splitMixedAssertions");
        Rule r = SYNTAX_RULES.get(f.type());
        if (r != null) return rule(Verdict.Line.SKELETON, f, r.category(), f.type(), e, "修正「" + f.scenario() + "」：" + e, r.tool());
        if (pathMissing(f))
            return rule(Verdict.Line.SKELETON, f, "PATH", "路徑不在 Swagger 裡", String.valueOf(ScriptBlocks.paths(f.snippet())), "修正「" + f.scenario() + "」的路徑", PATH_FIX.tool());
        return null;
    }

    private static boolean mixedAssertion(String snippet) {
        if (snippet == null) return false;
        boolean has4xx = false, has5xx = false;
        for (int c : ScriptBlocks.statusCodes(snippet)) {
            if (c >= 400 && c < 500) has4xx = true;
            if (c >= 500) has5xx = true;
        }
        return has4xx && has5xx;
    }

    private boolean pathMissing(Failure f) {
        if (spec == null || f.snippet() == null) return false;
        List<String> paths = ScriptBlocks.paths(f.snippet());
        List<String> methods = ScriptBlocks.methods(f.snippet());
        if (paths.isEmpty() || methods.isEmpty()) return false;
        String path = paths.get(0).replaceAll("^'|'$", "").replaceAll("<[^>]+>", "1");
        return !path.contains("+") && spec.matchEndpoint(methods.get(0).toUpperCase(), path) == null;
    }

    // ── B 線 ─────────────────────────────────────────────────────────

    /** @param resend 用同一個請求重打一次，回傳狀態碼；不穩定的結果不能採用。null = 不重打 */
    public List<Verdict> judgeParams(List<Failure> failures, ToIntFunction<Failure> resend) {
        List<Verdict> out = new ArrayList<>();
        for (Failure f : failures) {
            Verdict v = statusRule(Verdict.Line.PARAM, f, "API_BUG", "ENV");
            if (v == null) v = baseRowDataRule(f);
            if (v == null) v = rejudgeParam(f);
            if (resend != null && !Verdict.NEEDS_HUMAN.equals(v.category()) && !"ENV".equals(v.category())) {
                int again = resend.applyAsInt(f);
                if (again != f.status())
                    v = new Verdict(Verdict.Line.PARAM, f.key(), "ENV", "同一個請求重打結果不同（" + f.status() + " → " + again + "），結果不穩定",
                            "重打狀態碼 " + again, "重試一次", Verdict.Route.RETRY, "program");
            }
            out.add(v);
        }
        return out;
    }

    /**
     * 基準列的值都符合 Swagger，API 卻回 404 或 409：是參照的資料不存在或狀態衝突（例如 id 指到沒有的資料、
     * 數量超過庫存），換成 API 回傳過的值就能成功，不是 API 的錯。不交給 LLM，避免判成 API_BUG。
     */
    public static Verdict baseRowDataRule(Failure f) {
        if (f.key() == null || !f.key().contains(BASE_ROW_KEY) || (f.status() != 404 && f.status() != 409)) return null;
        return rule(Verdict.Line.PARAM, f, "PARAM_WRONG", "基準列回 " + f.status() + "：參照的資料不存在或狀態衝突，是資料問題",
                "實際狀態碼：" + f.status(), "換成 API 回傳過的真實值（id 類），數量類改成下邊界", null);
    }

    /** ParamRepairStage 建立基準列失敗時用的 key 片段 */
    public static final String BASE_ROW_KEY = "|基準列|";

    public Verdict rejudgeParam(Failure f) {
        return askUntilValid(Verdict.Line.PARAM, f, asker(AgentPrompts.AGENT2_PARAM, true));
    }

    // ── 合併線 ───────────────────────────────────────────────────────

    public List<Verdict> traceMerged(List<Failure> failures, List<String> mergeNotes) {
        List<Verdict> out = new ArrayList<>();
        for (Failure original : failures) {
            Failure f = withNotes(original, mergeNotes);
            Verdict rule = mergedRule(f);
            out.add(rule != null ? rule : askUntilValid(Verdict.Line.MERGED, f, asker(AgentPrompts.AGENT2_MERGED, true)));
        }
        return out;
    }

    public Verdict rejudgeMerged(Failure f, List<String> mergeNotes) {
        return askUntilValid(Verdict.Line.MERGED, withNotes(f, mergeNotes), asker(AgentPrompts.AGENT2_MERGED, true));
    }

    private static Failure withNotes(Failure f, List<String> mergeNotes) {
        return mergeNotes == null || mergeNotes.isEmpty() ? f : f.withNote("合併警告：" + String.join("；", mergeNotes));
    }

    private Verdict mergedRule(Failure f) {
        if (f.snippet() != null && (f.snippet().contains("@known-defect") || f.snippet().contains("@spec-issue"))) {
            boolean defect = f.snippet().contains("@known-defect");
            return rule(Verdict.Line.MERGED, f, defect ? "API" : "SPEC", "已經標記過，只寫進報告", defect ? "@known-defect" : "@spec-issue", "不要修改", null);
        }
        String request = f.request() == null ? "" : f.request();
        if (request.contains("%3C") || request.matches("(?s).*<[A-Za-z_][^<>\\s]*>.*"))
            return rule(Verdict.Line.MERGED, f, "MERGE", "請求裡有沒有代入的佔位符", request, "補上「" + f.scenario() + "」Examples 缺的欄位", "addExampleColumn");
        String error = f.error() == null ? "" : f.error();
        if (NOT_DEFINED.matcher(error).find())
            return rule(Verdict.Line.MERGED, f, "SCRIPT", "腳本裡有沒加引號的字", error, "把「" + f.scenario() + "」沒加引號的字補上引號", "quoteBareWord");
        Verdict status = statusRule(Verdict.Line.MERGED, f, "API", "ENV");
        if (status != null) return status;
        Set<Integer> asserted = assertedCodes(f);
        boolean expectAccept = asserted.stream().anyMatch(c -> c >= 200 && c < 300);
        boolean expectReject = !asserted.isEmpty() && asserted.stream().allMatch(c -> c >= 400);
        if (expectReject && f.status() >= 200 && f.status() < 300)
            return rule(Verdict.Line.MERGED, f, "API", "預期拒絕，API 卻接受", "實際狀態碼：" + f.status(), "API 沒有擋下錯誤的值", null);
        String method = request.split(" ", 2)[0];
        // 預期成功卻回 404 / 409：參照的資料不存在或和目前的資料衝突（例如 id 不存在、數量超過庫存）。
        // 值本身照 Swagger 是合法的，換成 API 真的有、狀態合適的資料就能測到原本要測的值，所以交給修復，
        // 但只准換參照用的 id，邊界值和數量不能換（MergedRepairTools 會擋）。修不好才寫進報告當資料狀態。
        if (expectAccept && (f.status() == 404 || f.status() == 409))
            return rule(Verdict.Line.MERGED, f, "PARAM", method + " 回 " + f.status() + "：參照的資料不存在或和目前的資料狀態衝突（例如 id 不存在、數量超過庫存）",
                    "實際狀態碼：" + f.status(),
                    "先用 fetchRealValues 取得 API 真實存在、狀態合適的資料（例如庫存足夠的商品、存在的 id），只換參照用的 id；數量、長度這類邊界值不要換",
                    "replaceExampleValue");
        return null;
    }

    /** 合併後實跑：預期成功卻回 404 或 409，是參照的資料不存在或狀態衝突。 */
    public static boolean isDataStateFailure(Failure f) {
        if (f == null || (f.status() != 404 && f.status() != 409)) return false;
        return assertedCodes(f).stream().anyMatch(c -> c >= 200 && c < 300);
    }

    private static Set<Integer> assertedCodes(Failure f) {
        Set<Integer> out = new java.util.LinkedHashSet<>();
        if (f.expected() == null) return out;
        var m = CODE.matcher(f.expected());
        while (m.find()) out.add(Integer.parseInt(m.group()));
        return out;
    }

    // ── 共用 ─────────────────────────────────────────────────────────

    private static Verdict statusRule(Verdict.Line line, Failure f, String apiCategory, String envCategory) {
        int s = f.status();
        if (s >= 500) return rule(line, f, apiCategory, "API 回 " + s, "實際狀態碼：" + s, "重現請求：" + f.request(), null);
        if (s == 401 || s == 403 || s == 407 || s == 429)
            return rule(line, f, envCategory, "認證或限流（" + s + "）", "實際狀態碼：" + s, "檢查環境後重試", null);
        if (s < 0 && f.error() != null && f.error().toLowerCase().contains("timeout"))
            return rule(line, f, envCategory, "逾時", f.error(), "重試一次", null);
        return null;
    }

    private static Verdict rule(Verdict.Line line, Failure f, String category, String reason, String evidence, String instruction, String tool) {
        return new Verdict(line, f.key(), category, reason, evidence, instruction, Verdict.routeOf(line, category), "rule", tool);
    }

    private Verdict askUntilValid(Verdict.Line line, Failure f, Asker asker) {
        if (asker == null) return human(line, f, "沒有模型，規則表判不出來");
        String input = f.promptText();
        String problem = null;
        for (int i = 0; i < MAX_ASKS; i++) {
            try {
                String reply = asker.ask(problem == null ? input : AgentPrompts.request("agent2_retry", "", "input", input, "problem", problem));
                JsonNode n = JSON.readTree(ParamJson.extract(reply));
                problem = violation(line, f, n, input);
                if (problem == null) {
                    String category = n.path("category").asText();
                    return new Verdict(line, f.key(), category, n.path("reason").asText(""), n.path("evidence").asText(""),
                            n.path("instruction").asText(""), Verdict.routeOf(line, category), "llm");
                }
            } catch (Exception e) {
                problem = "回覆不是合法的 JSON";
            }
        }
        return human(line, f, problem);
    }

    /** @return 不合規的原因；合規是 null */
    private static String violation(Verdict.Line line, Failure f, JsonNode n, String input) {
        String category = n.path("category").asText("");
        if (Verdict.NEEDS_HUMAN.equals(category)) return null;
        if (!line.allowed().contains(category)) return "category 只能是 " + line.allowed();
        String problem = evidenceProblem(f, n.path("evidence").asText(""), input);
        if (problem != null) return problem;
        String instruction = n.path("instruction").asText("");
        if (instruction.isBlank()) return "instruction 不能是空的";
        if (line == Verdict.Line.SKELETON && !f.wholeScript() && !pointsSomewhere(instruction, f)) return "instruction 要指到具體位置";
        return null;
    }

    /** 證據要來自錯誤訊息、實際回應或片段，至少 8 個字；這些都是空的才可以用輸入裡的狀態碼。 */
    private static String evidenceProblem(Failure f, String evidence, String input) {
        String e = squeeze(evidence);
        if (e.isEmpty()) return "evidence 要從輸入原文複製";
        String source = squeeze(f.evidenceText());
        if (source.isEmpty()) return squeeze(input).contains(e) ? null : "evidence 要從輸入原文複製";
        if (!source.contains(e)) return "evidence 要從錯誤訊息、實際回應或片段複製";
        return e.length() < Math.min(MIN_EVIDENCE, source.length()) ? "evidence 至少要 " + MIN_EVIDENCE + " 個字" : null;
    }

    private static boolean pointsSomewhere(String instruction, Failure f) {
        return instruction.contains(f.scenario()) || LOCATION.matcher(instruction).find();
    }

    private static String squeeze(String s) {
        return s.replaceAll("\\s+", "").toLowerCase();
    }

    private static Verdict human(Verdict.Line line, Failure f, String why) {
        return new Verdict(line, f.key(), Verdict.NEEDS_HUMAN, why, "", "", Verdict.Route.HUMAN, "program");
    }
}
