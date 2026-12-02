package Karate.agent;

import Karate.tools.KarateExecutor;
import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;
import Karate.tools.SwaggerSpec;
import Karate.tools.TestRow;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.ToIntFunction;

/**
 * 把偵錯、修復、驗證串成一條線，不通過就退回，超過輪數記入需人工。
 * 上限：A 線 3 輪、B 線 2 輪、合併線 3 輪。
 * 修復不能改預期：斷言由 RepairGuard 擋下，B 線只能換值，不能換類別。修不了的寫進報告，不退回 A、B 線。
 */
public final class RepairLoop {

    public static final int SKELETON_ROUNDS = 3;
    public static final int PARAM_ROUNDS = 2;
    public static final int MERGED_ROUNDS = 3;

    /**
     * @param script    修復後的腳本（B 線是 null）
     * @param rows      修復後的列（腳本線是 null）
     * @param verdicts  每一組失敗最後的判決
     * @param needHuman 超過輪數或判斷不了的項目
     * @param log       每一輪做了什麼
     */
    public record Report(String script, List<TestRow> rows, List<Verdict> verdicts, List<String> needHuman, List<String> log) {}

    private final ErrorJudgeAgent judge;
    private final RepairAgent repair;
    private final VerifyAgent verify;

    public RepairLoop(ErrorJudgeAgent judge, RepairAgent repair, VerifyAgent verify) {
        this.judge = judge;
        this.repair = repair;
        this.verify = verify;
    }

    // ── A 線 ─────────────────────────────────────────────────────────

    public Report runSkeleton(String script, List<Failure> failures, VerifyAgent.SkeletonEnv env) {
        String current = script;
        List<Verdict> verdicts = new ArrayList<>();
        List<String> needHuman = new ArrayList<>(), log = new ArrayList<>();
        for (Failure original : failures) {
            Failure f = original;
            Verdict v = judge.diagnoseSyntax(List.of(f)).get(0);
            for (int round = 1; ; round++) {
                if (v.route() == Verdict.Route.HUMAN) {
                    needHuman.add(f.scenario() + "：" + v.reason());
                    break;
                }
                if (round > SKELETON_ROUNDS) {
                    needHuman.add(f.scenario() + "：超過 " + SKELETON_ROUNDS + " 輪");
                    break;
                }
                RepairAgent.Result fixed = repair.repairSkeleton(current, f.scenario(), v);
                if (fixed.needsRejudge()) {
                    log.add(f.scenario() + " 第 " + round + " 輪：需重判（" + fixed.reason() + "）");
                    f = f.withNote(fixed.reason());
                    v = judge.rejudgeSyntax(f);
                    continue;
                }
                VerifyAgent.Result checked = verify.verifySkeleton(current, fixed.script(), f, v.category(), env);
                log.add(f.scenario() + " 第 " + round + " 輪：" + checked.decision() + " " + checked.failedChecks());
                if (checked.passed()) {
                    current = fixed.script();
                    break;
                }
                f = f.withNote(tried(fixed, checked));
                if (checked.decision() == VerifyAgent.Decision.BACK_TO_JUDGE) v = judge.rejudgeSyntax(f);
                else v = withInstruction(v, checked.instruction());
            }
            verdicts.add(v);
        }
        return new Report(current, null, verdicts, needHuman, log);
    }

    private static String tried(RepairAgent.Result fixed, VerifyAgent.Result checked) {
        return "用過的工具：" + fixed.changes() + "；還是錯的地方：" + checked.instruction();
    }

    // ── B 線 ─────────────────────────────────────────────────────────

    /**
     * @param targetsOf  這組失敗對應哪幾列
     * @param send       真的送出一列，回傳狀態碼
     * @param realValues B 線已收集、名稱對得上的真實值
     */
    public Report runParams(SwaggerSpec.Endpoint endpoint, List<TestRow> rows, List<Failure> failures,
                            Function<Failure, Set<Integer>> targetsOf, ToIntFunction<TestRow> send, ToIntFunction<Failure> resend,
                            Function<ParamConstraint, List<String>> realValues) {
        List<TestRow> current = rows;
        List<Verdict> verdicts = new ArrayList<>();
        List<String> needHuman = new ArrayList<>(), log = new ArrayList<>();
        for (Failure original : failures) {
            Failure f = original;
            Verdict v = judge.judgeParams(List.of(f), resend).get(0);
            Set<Integer> targets = targetsOf.apply(f);
            boolean done = false;
            for (int round = 1; round <= PARAM_ROUNDS && v.route() == Verdict.Route.PARAM_REPAIR && !done; round++) {
                RepairAgent.Result fixed = repair.repairParams(endpoint, current, targets, v, realValues);
                if (fixed.needsRejudge()) {
                    log.add(f.key() + " 第 " + round + " 輪：需重判（" + fixed.reason() + "）");
                    f = f.withNote(fixed.reason());
                    v = judge.rejudgeParam(f);
                    continue;
                }
                VerifyAgent.Result checked = verify.verifyParams(endpoint, current, fixed.rows(), targets, send, f.status());
                log.add(f.key() + " 第 " + round + " 輪：" + checked.decision() + " " + checked.failedChecks());
                if (checked.passed()) {
                    current = fixed.rows();
                    done = true;
                } else if (checked.decision() == VerifyAgent.Decision.BACK_TO_JUDGE) {
                    f = f.withNote(tried(fixed, checked));
                    v = judge.rejudgeParam(f);
                } else {
                    v = withInstruction(v, checked.instruction());
                }
            }
            verdicts.add(v);
            if (v.route() == Verdict.Route.HUMAN) needHuman.add(f.scenario() + "：" + v.reason());
            else if (v.route() == Verdict.Route.PARAM_REPAIR && !done) needHuman.add(f.key() + "：超過 " + PARAM_ROUNDS + " 輪");
        }
        return new Report(null, current, verdicts, needHuman, log);
    }

    // ── 合併線 ───────────────────────────────────────────────────────

    /**
     * @param passedBefore 修復前通過的列（rowId）
     * @param memory       判決紀錄：外層每一輪都用同一份，判過的不再問
     * @param known        B 線判過的值；沒有就回 null
     */
    public Report runMerged(String script, List<Failure> failures, List<String> mergeNotes, Set<String> passedBefore,
                            VerifyAgent.MergedEnv env, Map<String, Verdict> memory, Function<Failure, Verdict> known) {
        String current = script;
        Set<String> passed = new LinkedHashSet<>(passedBefore);
        List<Verdict> verdicts = new ArrayList<>();
        List<String> needHuman = new ArrayList<>(), log = new ArrayList<>();
        for (Failure original : failures) {
            Failure f = original;
            Verdict v = memory.get(f.key());
            if (v == null && known != null) v = known.apply(f);
            if (v == null) v = judge.traceMerged(List.of(f), mergeNotes).get(0);
            if (v.route() == Verdict.Route.RETRY && !"reuse".equals(v.decidedBy())) {
                boolean recovered = retry(current, f, env);
                log.add(f.key() + "：環境問題，重跑一次" + (recovered ? "通過" : "還是失敗"));
                if (!recovered) v = report(v, "重跑一次還是失敗");
            }
            // 資料狀態（404 / 409）不在這裡擋：要換的是參照用的 id，不是規則表算出來的邊界值
            if ("PARAM".equals(v.category()) && v.route() == Verdict.Route.SCRIPT_REPAIR && env.spec() != null && f.endpoint() != null
                    && !ErrorJudgeAgent.isDataStateFailure(f)
                    && MergedRepairTools.onlyRuleValues(ScriptBlocks.get(current, f.scenario()), env.spec().endpoint(f.endpoint()), f.rows())) {
                log.add(f.key() + "：規則表算出來的值，不換，寫進報告");
                v = report(v, "規則表算出來的值被拒絕，是測試找到的問題");
            }
            boolean done = false;
            for (int round = 1; v.route() == Verdict.Route.SCRIPT_REPAIR && !done; round++) {
                if (round > MERGED_ROUNDS) {
                    // 找不到狀態合適的真實資料：和原本一樣當資料狀態寫進報告，不算要人工處理的問題
                    v = ErrorJudgeAgent.isDataStateFailure(f) ? report(v, "換成 API 的真實資料後還是 " + f.status() + "，當作資料狀態寫進報告")
                            : human(v, "超過 " + MERGED_ROUNDS + " 輪，交給使用者判斷");
                    break;
                }
                RepairAgent.Result fixed = repair.repairMerged(current, f, v);
                if (fixed.needsRejudge()) {
                    log.add(f.scenario() + " 第 " + round + " 輪：需重判（" + fixed.reason() + "）");
                    f = f.withNote(fixed.reason());
                    v = judge.rejudgeMerged(f, mergeNotes);
                    continue;
                }
                VerifyAgent.Result checked = verify.verifyMerged(current, fixed.script(), f, v.category(), passed, env);
                log.add(f.scenario() + " 第 " + round + " 輪：" + checked.decision() + " " + checked.failedChecks());
                if (checked.passed()) {
                    current = fixed.script();
                    passed.addAll(checked.passedRows());
                    done = true;
                } else if (checked.decision() == VerifyAgent.Decision.BACK_TO_JUDGE) {
                    f = f.withNote(tried(fixed, checked));
                    v = judge.rejudgeMerged(f, mergeNotes);
                } else {
                    v = withInstruction(v, checked.instruction());
                }
            }
            if (v.route() == Verdict.Route.HUMAN && !memory.containsKey(f.key())) needHuman.add(f.scenario() + "：" + v.reason());
            memory.put(f.key(), done ? v : frozen(v));
            verdicts.add(v);
        }
        return new Report(current, null, verdicts, needHuman, log);
    }

    private static boolean retry(String script, Failure f, VerifyAgent.MergedEnv env) {
        KarateExecutor.ExecutionResult result = env.run().apply(ScriptBlocks.subset(script, f.scenario(), env.graph(), env.spec()));
        for (KarateExecutor.ScenarioRecord r : result.getScenarioRecords())
            if (!r.isPassed() && !r.isSkipped() && r.getName().equals(f.scenario()) && (f.rows().isEmpty() || f.rows().contains(r.getExampleIndex()))) return false;
        return true;
    }

    private static Verdict withInstruction(Verdict v, String instruction) {
        return new Verdict(v.line(), v.failureKey(), v.category(), v.reason(), v.evidence(), instruction, v.route(), v.decidedBy(), v.tool());
    }

    private static Verdict report(Verdict v, String reason) {
        return new Verdict(v.line(), v.failureKey(), v.category(), reason, v.evidence(), v.instruction(), Verdict.Route.SPEC_REPORT, v.decidedBy(), v.tool());
    }

    private static Verdict human(Verdict v, String reason) {
        return new Verdict(v.line(), v.failureKey(), v.category(), reason, v.evidence(), v.instruction(), Verdict.Route.HUMAN, v.decidedBy(), v.tool());
    }

    /** 這一組已經處理過：外層下一輪直接沿用，不再判、不再修、不再重跑。 */
    private static Verdict frozen(Verdict v) {
        Verdict.Route route = v.route() == Verdict.Route.SCRIPT_REPAIR || v.route() == Verdict.Route.RETRY ? Verdict.Route.SPEC_REPORT : v.route();
        return new Verdict(v.line(), v.failureKey(), v.category(), v.reason(), v.evidence(), v.instruction(), route, "reuse", v.tool());
    }

    /** 一列的編號：Scenario 名稱和 Examples 的第幾列。 */
    public static String rowId(KarateExecutor.ScenarioRecord r) {
        return r.getName() + "#" + r.getExampleIndex();
    }

    /** 這次實跑通過的列。 */
    public static Set<String> passedRows(List<KarateExecutor.ScenarioRecord> records) {
        Set<String> out = new LinkedHashSet<>();
        for (KarateExecutor.ScenarioRecord r : records) if (r.isPassed() && !r.isSkipped()) out.add(rowId(r));
        return out;
    }
}
