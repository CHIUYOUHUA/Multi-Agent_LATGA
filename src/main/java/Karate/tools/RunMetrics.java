package Karate.tools;

import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一次執行的實驗指標（消融實驗用）。開關不同的 Agent 各跑一次，比較這些數字，
 * 就知道加上那個 Agent 有沒有變好。每次執行存一份到 output/metrics/。
 */
public final class RunMetrics {

    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    /** 每個區段是一個 Map，例如 aLine / bLine / realRun / finalScript。 */
    private final Map<String, Object> data = new LinkedHashMap<>();

    public synchronized Map<String, Object> section(String name) {
        @SuppressWarnings("unchecked")
        Map<String, Object> s = (Map<String, Object>) data.computeIfAbsent(name, k -> new LinkedHashMap<String, Object>());
        return s;
    }

    public synchronized void put(String section, String key, Object value) {
        section(section).put(key, value);
    }

    public synchronized void increment(String section, String key, int by) {
        section(section).merge(key, by, (a, b) -> (Integer) a + (Integer) b);
    }

    @SuppressWarnings("unchecked")
    public synchronized void append(String section, String key, Object value) {
        ((List<Object>) section(section).computeIfAbsent(key, k -> new ArrayList<>())).add(value);
    }

    public synchronized String toJson() {
        try {
            return JSON.writeValueAsString(data);
        } catch (Exception e) {
            return "{}";
        }
    }

    public void saveTo(Path dir, String runId) {
        try {
            Files.createDirectories(dir);
            Files.writeString(dir.resolve(runId + ".json"), toJson(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            System.out.println("   無法寫出實驗指標: " + e.getMessage());
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 最終腳本的參數覆蓋：每個端點的每個參數有沒有測到合法值、違規值、邊界值
    // ════════════════════════════════════════════════════════════════════════

    private static Map<String, Object> agentCoverage(SwaggerSpec.Endpoint ep, ParamConstraint p, Set<String> values) {
        int total = 0, hit = 0;
        for (ParamCandidateFinder.Candidate c : ParamCandidateFinder.find(p)) {
            if (!c.partition().startsWith("BVA")) continue;
            total++;
            if (values.contains(c.value())) hit++;
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("param", ep.key + " " + p.name);
        row.put("hasValidValue", values.stream().anyMatch(v -> p.validate(v) == null));
        row.put("hasInvalidValue", values.stream().anyMatch(v -> p.validate(v) != null));
        row.put("boundaryValuesTotal", total);
        row.put("boundaryValuesCovered", hit);
        return row;
    }

    public static Map<String, Object> analyzeScript(String script, SwaggerSpec spec) {
        // 端點 → 參數 → Examples 出現過的值
        Map<String, Map<String, Set<String>>> seen = new LinkedHashMap<>();
        Set<String> coveredEndpoints = new LinkedHashSet<>();
        // 依斷言分開記：沒有邊界的參數看不出值是否違規，要看腳本預期 API 接受還是拒絕
        Map<String, Map<String, Set<String>>> expectedAccepted = new LinkedHashMap<>();
        Map<String, Map<String, Set<String>>> expectedRejected = new LinkedHashMap<>();

        for (ScriptCalls.Call call : ScriptCalls.parse(script)) {
            SwaggerSpec.Endpoint ep = spec.matchEndpoint(call.method(), call.path());
            if (ep != null) coveredEndpoints.add(ep.key);
        }

        String[] blocks = script.split("(?m)(?=^\\s*Scenario(?:\\s+Outline)?\\s*:)");
        for (String block : blocks) {
            List<ScriptCalls.Call> calls = ScriptCalls.parse(block);
            if (calls.isEmpty()) continue;
            // 先建立再刪除的 Outline 有兩個請求，參數屬於最後一個
            ScriptCalls.Call target = calls.get(calls.size() - 1);
            SwaggerSpec.Endpoint ep = spec.matchEndpoint(target.method(), target.path());
            if (ep == null) continue;
            collectExamples(block, ep, seen.computeIfAbsent(ep.key, k -> new LinkedHashMap<>()));
            if (block.contains(StatusSets.NEG_4XX_MATCH))
                collectExamples(block, ep, expectedRejected.computeIfAbsent(ep.key, k -> new LinkedHashMap<>()));
            else if (block.contains(StatusSets.POSITIVE_MATCH) && !block.contains(TestRow.NEG_ACCEPTED))
                collectExamples(block, ep, expectedAccepted.computeIfAbsent(ep.key, k -> new LinkedHashMap<>()));
        }

        int totalParams = 0, inScript = 0, withValid = 0, withInvalid = 0, invalidPossible = 0, bvaTotal = 0, bvaHit = 0;
        List<String> missingParams = new ArrayList<>(), noInvalid = new ArrayList<>(), missedBoundaries = new ArrayList<>(), protectedBoundaries = new ArrayList<>();
        List<Map<String, Object>> enumerated = new ArrayList<>();
        // Swagger 以外的參數分開算：併進去的話分母不同，和沒開 Agent 的結果就不能比較
        List<Map<String, Object>> agentParams = new ArrayList<>();
        int enumerationReached = 0;

        for (SwaggerSpec.Endpoint ep : spec.endpoints()) {
            Map<String, Set<String>> params = seen.getOrDefault(ep.key, Map.of());
            for (ParamConstraint p : ParamRowValidator.rowParams(ep)) {
                if (p.agentDeclared) {
                    agentParams.add(agentCoverage(ep, p, params.getOrDefault(p.name, Set.of())));
                    continue;
                }
                totalParams++;
                String id = ep.key + " " + p.name;
                Set<String> values = params.getOrDefault(p.name, Set.of());
                if (values.isEmpty()) {
                    missingParams.add(id);
                } else {
                    inScript++;
                }
                boolean valid = false, invalid = false;
                for (String v : values) {
                    if (SpecialValues.CREATED.equals(v) || p.validate(v) == null) valid = true;
                    else invalid = true;
                }
                if (valid) withValid++;
                if (invalid) withInvalid++;

                if (ParamCandidateFinder.usesEnumeration(p)) {
                    int accepted = expectedAccepted.getOrDefault(ep.key, Map.of()).getOrDefault(p.name, Set.of()).size();
                    int rejected = expectedRejected.getOrDefault(ep.key, Map.of()).getOrDefault(p.name, Set.of()).size();
                    boolean reached = accepted >= ParamCandidateFinder.ENUMERATION_VALID_TARGET
                            && rejected >= ParamCandidateFinder.ENUMERATION_REJECTED_TARGET;
                    if (reached) enumerationReached++;
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("param", id);
                    row.put("acceptedValues", accepted);
                    row.put("rejectedValues", rejected);
                    row.put("reachedTarget", reached);
                    enumerated.add(row);
                }

                boolean canViolate = false;
                for (ParamCandidateFinder.Candidate c : ParamCandidateFinder.find(p)) {
                    if (c.kind() == ParamCandidateFinder.Kind.INVALID) canViolate = true;
                    if (c.partition().startsWith("BVA")) {
                        // 刪掉這個 id 的資料會破壞 API 原本的資料，刻意不測，分開列出
                        if ("DELETE".equals(ep.method) && "path".equals(p.in) && c.kind() != ParamCandidateFinder.Kind.INVALID) {
                            protectedBoundaries.add(id + "=" + c.value() + "（" + c.partition() + "）");
                            continue;
                        }
                        bvaTotal++;
                        if (values.contains(c.value())) bvaHit++;
                        else missedBoundaries.add(id + "=" + c.value() + "（" + c.partition() + "）");
                    }
                }
                if (canViolate) {
                    invalidPossible++;
                    if (!invalid) noInvalid.add(id);
                }
            }
        }

        Map<String, Integer> methods = new LinkedHashMap<>();
        for (SwaggerSpec.Endpoint ep : spec.endpoints()) methods.merge(ep.method + "_total", 1, Integer::sum);
        for (String key : coveredEndpoints) methods.merge(key.substring(0, key.indexOf(' ')) + "_covered", 1, Integer::sum);

        List<String> missingEndpoints = new ArrayList<>(spec.endpointKeys());
        missingEndpoints.removeAll(coveredEndpoints);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("endpointsTotal", spec.endpoints().size());
        out.put("endpointsCovered", coveredEndpoints.size());
        out.put("missingEndpoints", missingEndpoints);
        out.put("methods", methods);
        out.put("paramsTotal", totalParams);
        out.put("paramsInScript", inScript);
        out.put("paramsWithValidValue", withValid);
        out.put("paramsWithInvalidValue", withInvalid);
        out.put("paramsThatCanBeViolated", invalidPossible);
        out.put("boundaryValuesTotal", bvaTotal);
        out.put("boundaryValuesCovered", bvaHit);
        out.put("missingParams", missingParams);
        out.put("paramsWithoutInvalidValue", noInvalid);
        out.put("missedBoundaryValues", missedBoundaries);
        out.put("boundaryValuesNotTestedToProtectData", protectedBoundaries);
        out.put("enumerationParamsTotal", enumerated.size());
        out.put("enumerationParamsReachedTarget", enumerationReached);
        out.put("enumerationParams", enumerated);
        out.put("agentParams", agentParams);
        return out;
    }

    private static void collectExamples(String block, SwaggerSpec.Endpoint ep, Map<String, Set<String>> out) {
        List<String> headers = null;
        boolean inExamples = false;
        for (String line : block.split("\\R")) {
            String t = line.trim();
            if (t.startsWith("Examples:")) {
                inExamples = true;
                headers = null;
                continue;
            }
            if (!inExamples || !t.startsWith("|")) continue;
            List<String> cells = new ArrayList<>();
            for (String c : t.substring(1, t.endsWith("|") ? t.length() - 1 : t.length()).split("(?<!\\\\)\\|", -1)) cells.add(c.trim());
            if (headers == null) {
                headers = cells;
                continue;
            }
            for (int i = 0; i < Math.min(headers.size(), cells.size()); i++) {
                if (headers.get(i).endsWith("!")) {
                    TypedOutline.decode(ep, headers.get(i), cells.get(i)).forEach((name, value) ->
                            out.computeIfAbsent(name, k -> new LinkedHashSet<>()).add(value));
                    continue;
                }
                ParamConstraint p = ep.param(headers.get(i));
                if (p == null) continue;
                // 型別錯誤的 body 值在 Examples 裡會加雙引號
                out.computeIfAbsent(p.name, k -> new LinkedHashSet<>()).add(cells.get(i).replaceAll("^\"|\"$", ""));
            }
        }
    }
}
