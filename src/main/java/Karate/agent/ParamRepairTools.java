package Karate.agent;

import Karate.tools.ParamCandidateFinder;
import Karate.tools.ParamRowValidator;
import Karate.tools.SpecialValues;
import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;
import Karate.tools.SwaggerSpec;
import Karate.tools.TestRow;


import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 參數修復的工具：只能改被指定的列，其他列碰不到。值還是由同一套規則產生。 */
final class ParamRepairTools {

    private final SwaggerSpec.Endpoint endpoint;
    private final SwaggerSpec spec;
    private final Set<Integer> targets;
    private final List<TestRow> rows;
    private final List<String> applied = new ArrayList<>();

    ParamRepairTools(SwaggerSpec.Endpoint endpoint, List<TestRow> rows, Set<Integer> targets, SwaggerSpec spec) {
        this.endpoint = endpoint;
        this.spec = spec;
        this.rows = new ArrayList<>(rows);
        this.targets = targets;
    }

    List<TestRow> rows()    { return rows; }
    List<String> applied()  { return applied; }

    @Tool("列出要修的列：編號、類別、目前的值、違反什麼。")
    public String listTargets() {
        StringBuilder sb = new StringBuilder();
        for (int i : targets) sb.append(i).append("：").append(rows.get(i).cls()).append(' ').append(rows.get(i).values())
                .append(" 違反=").append(rows.get(i).violated()).append('\n');
        return sb.toString();
    }

    @Tool("清理一列的值：去掉多餘的引號和前後空白。")
    public String cleanValues(@P("列的編號") int rowIndex) {
        if (!targets.contains(rowIndex)) return "ERROR: 第 " + rowIndex + " 列不是要修的列";
        TestRow r = rows.get(rowIndex);
        Map<String, String> values = new LinkedHashMap<>();
        r.values().forEach((k, v) -> values.put(k, SpecialValues.isShapeKey(k) ? v : v.trim().replaceAll("^['\"]|['\"]$", "")));
        if (values.equals(r.values())) return "cleanValues：沒有任何改變";
        rows.set(rowIndex, new TestRow(r.endpointKey(), r.cls(), values, r.violated(), r.source(), r.confirmed()));
        applied.add("cleanValues " + rowIndex);
        return "cleanValues：已修改 " + values;
    }

    @Tool("重新給一列某個參數的值：proposedValue 留空時用等價劃分和邊界規則的下一個候選值；候選值用完才由你想一個值填進去，值要通過約束驗證。")
    public String regenParamValues(@P("列的編號") int rowIndex, @P("參數名稱") String paramName, @P("你想的值（可留空）") String proposedValue) {
        if (!targets.contains(rowIndex)) return "ERROR: 第 " + rowIndex + " 列不是要修的列";
        ParamConstraint p = endpoint.param(paramName);
        if (p == null) return "ERROR: 參數 " + paramName + " 不在這個端點裡";
        TestRow r = rows.get(rowIndex);
        String old = r.values().get(p.name);
        String value = proposedValue == null || proposedValue.isBlank() ? nextCandidate(p, r.cls(), old) : proposedValue.trim();
        if (value == null) return "regenParamValues：候選值用完了，請依參數語意想一個值放進 proposedValue";
        Map<String, String> values = new LinkedHashMap<>(r.values());
        values.put(p.name, value);
        ParamRowValidator.Verdict verdict = ParamRowValidator.check(endpoint, r.cls(), values, r.violated(), "program", false, false);
        if (!verdict.accepted()) return "regenParamValues：" + value + " 不能用：" + verdict.reason();
        rows.set(rowIndex, new TestRow(r.endpointKey(), r.cls(), values, r.violated(), r.source(), r.confirmed()));
        applied.add("regenParamValues " + rowIndex + " " + p.name);
        return "regenParamValues：" + p.name + " 改成 " + value;
    }

    @Tool("填值前先確認一個值符不符合這個參數的約束。回傳 VALID，或 INVALID 加上違反的原因。")
    public String checkValue(@P("參數名稱") String paramName, @P("要檢查的值") String value) {
        ParamConstraint p = endpoint.param(paramName);
        if (p == null) return "ERROR: 參數 " + paramName + " 不在這個端點裡";
        String problem = p.validate(value);
        return problem == null ? "VALID" : "INVALID: " + problem;
    }

    @Tool("呼叫真實 API 沒有路徑參數的 GET 端點，取得回應裡真實存在的值（例如 id）。records 是每一筆資料的欄位，看得出 id 和其他欄位的對應（例如哪個商品庫存夠）。")
    public String fetchRealValues(@P("Swagger 裡的 GET 端點路徑，例如 /resources") String path) {
        return ParamTools.fetchRealValues(spec, path);
    }

    /** 同類別還沒用過的候選值，邊界值優先。 */
    private String nextCandidate(ParamConstraint p, String cls, String old) {
        List<String> used = new ArrayList<>();
        rows.stream().filter(x -> x.cls().equals(cls)).forEach(x -> used.add(x.values().get(p.name)));
        for (ParamCandidateFinder.Candidate c : ParamCandidateFinder.forClass(p, cls)) {
            if (c.value().equals(old) || c.value().isEmpty() || SpecialValues.isToken(c.value()) || used.contains(c.value())) continue;
            return c.value();
        }
        return null;
    }

    /** 後驗證：只改指定的列、值符合約束、類別的列數沒變少。 */
    List<String> violations(List<TestRow> before) {
        List<String> out = new ArrayList<>();
        if (before.size() != rows.size()) out.add("列數被改了");
        for (int i = 0; i < Math.min(before.size(), rows.size()); i++) {
            TestRow now = rows.get(i);
            if (!targets.contains(i)) {
                if (!now.equals(before.get(i))) out.add("改到了不該改的第 " + i + " 列");
                continue;
            }
            if (!now.cls().equals(before.get(i).cls())) out.add("第 " + i + " 列的類別被改了");
            ParamRowValidator.Verdict v = ParamRowValidator.check(endpoint, now.cls(), now.values(), now.violated(), "program", false, false);
            if (!v.accepted()) out.add("第 " + i + " 列：" + v.reason());
        }
        return out;
    }
}
