package Karate;

import Karate.tools.Combinations;
import Karate.tools.ParamCandidateFinder;
import Karate.tools.SwaggerSpec;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 實驗對照組：兩兩組合要涵蓋每一對值，全部組合超過上限要回到 BCC。 */
class CombinationsTest {

    private static final String SWAGGER = """
            {"openapi":"3.0.0","paths":{"/things":{"post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object",
              "properties":{"a":{"type":"integer","minimum":1,"maximum":4},"b":{"type":"integer","minimum":0,"maximum":200},
                            "c":{"type":"string","enum":["x","y","z"]},"d":{"type":"boolean"}}}}}},
              "responses":{"201":{"description":"ok"}}}}}}
            """;

    @Test
    void pairwiseCoversEveryPairOfValidValues() {
        SwaggerSpec spec = SwaggerSpec.parse(SWAGGER);
        SwaggerSpec.Endpoint ep = spec.endpoint("POST /things");
        Map<String, String> base = new LinkedHashMap<>();
        for (String p : List.of("a", "b", "c", "d")) base.put(p, ParamCandidateFinder.typical(ep.param(p)));
        List<Map<String, String>> rows = Combinations.positive(ep, base, Combinations.Mode.PAIRWISE);
        assertNotNull(rows);

        List<Map<String, String>> all = new java.util.ArrayList<>(rows);
        all.add(base);
        for (String p : List.of("a", "b", "c", "d"))
            for (String q : List.of("a", "b", "c", "d")) {
                if (p.compareTo(q) >= 0) continue;
                Set<String> covered = new HashSet<>();
                for (Map<String, String> r : all) covered.add(r.get(p) + "|" + r.get(q));
                for (ParamCandidateFinder.Candidate vp : ParamCandidateFinder.forClass(ep.param(p), "POSITIVE"))
                    for (ParamCandidateFinder.Candidate vq : ParamCandidateFinder.forClass(ep.param(q), "POSITIVE"))
                        assertTrue(covered.contains(vp.value() + "|" + vq.value()), p + "=" + vp.value() + "、" + q + "=" + vq.value() + " 沒有涵蓋：" + rows);
            }

        List<Map<String, String>> full = Combinations.positive(ep, base, Combinations.Mode.ALL);
        if (full != null) assertTrue(rows.size() < full.size(), rows.size() + " vs " + full.size());
    }

    @Test
    void allCombinationsFallBackToBccWhenTooMany() {
        String big = SWAGGER.replace("\"d\":{\"type\":\"boolean\"}", "\"d\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":9},"
                + "\"e\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":9},\"f\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":9}");
        SwaggerSpec.Endpoint ep = SwaggerSpec.parse(big).endpoint("POST /things");
        Map<String, String> base = new LinkedHashMap<>();
        for (String p : List.of("a", "b", "c", "d", "e", "f")) base.put(p, ParamCandidateFinder.typical(ep.param(p)));
        assertNull(Combinations.positive(ep, base, Combinations.Mode.ALL), "超過 " + Combinations.MAX_ALL + " 組要回到 BCC");
        assertNull(Combinations.positive(ep, base, Combinations.Mode.BCC));
    }
}
