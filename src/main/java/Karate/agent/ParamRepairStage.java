package Karate.agent;

import Karate.tools.ParamCandidateFinder;
import Karate.tools.ParamHttpVerifier;
import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;
import Karate.tools.SwaggerSpec;
import Karate.tools.TestRow;

import dev.langchain4j.model.chat.ChatModel;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * B 線的偵錯、修復、驗證。
 *   不合法的值卻被接受：Swagger 有寫限制是 API 的問題，Swagger 沒寫不算 API 的錯，都只寫報告。
 *   規則表算出來的值被拒絕：預設是 API 的問題，不換值，否則會把問題蓋掉；LLM 要有證據才能改判。
 *   Agent 想的值、基準列：LLM 判斷，判定是值本身不好才修。
 */
public final class ParamRepairStage {

    private static final int MAX_RESPONSE = 500;
    private static final Set<String> RULE_VALUE_VERDICTS = Set.of("ENV", "SPEC_WRONG", "SPEC_UNDEFINED", "API_BUG");

    /** B 線判過的值，合併後沿用。 */
    public record Known(String endpointKey, Map<String, String> values, Verdict verdict) {}

    /** @param verdicts 每一組的判決；repaired 修復記錄；needHuman 判斷不了或超過輪數；known 只寫報告的判決 */
    public record Result(List<String> verdicts, List<String> repaired, List<String> needHuman, List<Known> known) {}

    private final SwaggerSpec spec;
    private final ParamHttpVerifier verifier;
    private final ErrorJudgeAgent judge;
    private final RepairLoop loop;
    private final List<String> verdicts = new ArrayList<>(), repaired = new ArrayList<>(), needHuman = new ArrayList<>();
    private final List<Known> known = new ArrayList<>();

    public ParamRepairStage(SwaggerSpec spec, ParamHttpVerifier verifier, ChatModel model) {
        this.spec = spec;
        this.verifier = verifier;
        this.judge = new ErrorJudgeAgent(model, spec);
        this.loop = new RepairLoop(judge, new RepairAgent(model, spec), new VerifyAgent(model));
    }

    /** 基準列被拒絕：修好才能驗證這個端點其他的列。修不好回傳 null。 */
    public Map<String, String> repairBase(SwaggerSpec.Endpoint ep, Map<String, String> start, int status, String response) {
        TestRow row = new TestRow(ep.key, TestRow.POSITIVE, start, "", "program", false);
        Failure failure = new Failure(ep.key + ErrorJudgeAgent.BASE_ROW_KEY + status, ep.key + " 基準列", ep.key, null, null, String.valueOf(start),
                status, shorten(response), "這些值符合 Swagger，預期 API 接受", 1, null);
        RepairLoop.Report done = loop.runParams(ep, List.of(row), List.of(failure), f -> Set.of(0), verifier::statusOf, f -> verifier.statusOf(row), verifier::realValuesFor);
        done.verdicts().forEach(v -> verdicts.add(text(failure, v)));
        repaired.addAll(done.log());
        needHuman.addAll(done.needHuman());
        TestRow now = done.rows().get(0);
        return now.equals(row) ? null : now.values();
    }

    /** 基準列都處理完之後，處理其他比對不符合的列。 */
    public Result run(ParamHttpVerifier.Report report) {
        report.apiSuspects.forEach(s -> verdicts.add(s + "：API_BUG（rule）Swagger 有寫這個限制，API 沒有照做"));
        report.needsJudgement.forEach(s -> verdicts.add(s + "：SPEC_UNDEFINED（rule）Swagger 沒寫，不算 API 的錯"));

        Map<String, List<ParamHttpVerifier.Rejected>> groups = new LinkedHashMap<>();
        for (ParamHttpVerifier.Rejected r : report.rejected)
            groups.computeIfAbsent(r.endpointKey() + "|" + r.param() + "|" + r.status() + "|" + fromRuleTable(r), k -> new ArrayList<>()).add(r);

        for (Map.Entry<String, List<ParamHttpVerifier.Rejected>> group : groups.entrySet()) {
            ParamHttpVerifier.Rejected first = group.getValue().get(0);
            SwaggerSpec.Endpoint ep = spec.endpoint(first.endpointKey());
            Failure failure = failure(group.getKey(), first, group.getValue().size());
            TestRow sample = new TestRow(ep.key, TestRow.POSITIVE, first.values(), "", "program", false);

            if (fromRuleTable(first)) {
                Verdict v = ruleValueVerdict(judge.judgeParams(List.of(failure), f -> verifier.statusOf(sample)).get(0));
                verdicts.add(text(failure, v));
                group.getValue().forEach(r -> known.add(new Known(r.endpointKey(), r.values(), v)));
                continue;
            }

            List<TestRow> rows = new ArrayList<>();
            for (TestRow r : report.table.rows()) if (r.endpointKey().equals(ep.key)) rows.add(r);
            Set<Integer> targets = new LinkedHashSet<>();
            for (ParamHttpVerifier.Rejected r : group.getValue())
                for (int i = 0; i < rows.size(); i++)
                    if (TestRow.POSITIVE.equals(rows.get(i).cls()) && rows.get(i).values().equals(r.values())) targets.add(i);

            RepairLoop.Report done = loop.runParams(ep, rows, List.of(failure), f -> targets, verifier::statusOf, f -> verifier.statusOf(sample), verifier::realValuesFor);
            done.verdicts().forEach(v -> {
                verdicts.add(text(failure, v));
                if (v.route() == Verdict.Route.SPEC_REPORT || v.route() == Verdict.Route.DEFECT_REPORT)
                    group.getValue().forEach(r -> known.add(new Known(r.endpointKey(), r.values(), v)));
            });
            repaired.addAll(done.log());
            needHuman.addAll(done.needHuman());
            report.table.replaceEndpoint(ep.key, done.rows());
        }
        return new Result(verdicts, repaired, needHuman, known);
    }

    /** 合併線：B 線判過同一個端點、同一組值，就沿用它的判決，只寫報告。 */
    public static Verdict reuse(List<Known> known, Failure f) {
        if (f.endpoint() == null || f.request() == null) return null;
        String request = decoded(f.request());
        for (Known k : known) {
            if (!k.endpointKey().equals(f.endpoint()) || "ENV".equals(k.verdict().category())) continue;
            if (k.values().values().stream().allMatch(request::contains)) {
                String category = "API_BUG".equals(k.verdict().category()) ? "API" : "SPEC";
                return new Verdict(Verdict.Line.MERGED, f.key(), category, "B 線判過：" + k.verdict().reason(), k.verdict().evidence(), "",
                        Verdict.routeOf(Verdict.Line.MERGED, category), "reuse");
            }
        }
        return null;
    }

    private static String decoded(String request) {
        try {
            return java.net.URLDecoder.decode(request, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return request;
        }
    }

    /** 規則表算的值完全依照 Swagger，被拒絕預設是 API 的問題；LLM 有證據才能改判 Swagger 的問題。 */
    private static Verdict ruleValueVerdict(Verdict v) {
        if (RULE_VALUE_VERDICTS.contains(v.category())) return v;
        return new Verdict(Verdict.Line.PARAM, v.failureKey(), "API_BUG", "值完全依照 Swagger，API 卻拒絕", v.evidence(), "", Verdict.Route.DEFECT_REPORT, "program");
    }

    private boolean fromRuleTable(ParamHttpVerifier.Rejected r) {
        ParamConstraint p = spec.endpoint(r.endpointKey()).param(r.param());
        if (p == null) return true;     // 不知道是哪個參數，不能換值
        String value = r.values().get(p.name);
        return ParamCandidateFinder.find(p).stream().anyMatch(c -> c.value().equals(value));
    }

    private static Failure failure(String key, ParamHttpVerifier.Rejected r, int size) {
        return new Failure(key, r.endpointKey() + " " + r.param(), r.endpointKey(), null, null, String.valueOf(r.values()),
                r.status(), shorten(r.response()), "這些值符合 Swagger，預期 API 接受", size, null);
    }

    private static String shorten(String response) {
        return response != null && response.length() > MAX_RESPONSE ? response.substring(0, MAX_RESPONSE) + "..." : response;
    }

    private static String text(Failure f, Verdict v) {
        return f.scenario() + " 回 " + f.status() + "：" + v.category() + "（" + v.decidedBy() + "）" + v.reason();
    }
}
