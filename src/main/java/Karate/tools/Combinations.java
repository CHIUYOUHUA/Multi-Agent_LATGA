package Karate.tools;

import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 正向列的組合方式（BCC 一次只換一個值、MBCC 多個基準列各自一次換一個值，都不在這裡產生，由 ParamHttpVerifier 處理；
 * 下面兩種是對照組）：
 *   PAIRWISE：任兩個參數的合法值組合都至少出現一次（IPOG 式的貪婪演算法，Lei et al. 2007）
 *   ALL：全部組合；超過 {@link #MAX_ALL} 組的端點不適用，回到 BCC
 * 只組合合法值（等價類別和邊界值），負向列和 BCC 一樣一列一個錯誤。路徑參數用基準列的真實值。
 */
public final class Combinations {

    private Combinations() {}

    public enum Mode { BCC, MBCC, PAIRWISE, ALL }

    /** 全部組合的上限：超過就是組合爆炸，這個端點用 BCC */
    public static final int MAX_ALL = 50;

    private record Factor(String name, List<String> values) {}

    /**
     * @return 正向列（不含基準列本身）；null 表示這個端點不適用（全部組合超過上限），呼叫端用 BCC
     */
    public static List<Map<String, String>> positive(SwaggerSpec.Endpoint ep, Map<String, String> base, Mode mode) {
        if (mode == Mode.BCC || mode == Mode.MBCC || base == null) return null;
        List<Factor> factors = factors(ep, base);
        List<String[]> tests = mode == Mode.ALL ? all(factors) : pairwise(factors);
        if (tests == null) return null;
        List<Map<String, String>> out = new ArrayList<>();
        Set<Map<String, String>> seen = new LinkedHashSet<>();
        seen.add(base);
        for (String[] t : tests) {
            Map<String, String> values = new LinkedHashMap<>(base);
            for (int i = 0; i < factors.size(); i++) if (t[i] != null) values.put(factors.get(i).name, t[i]);
            if (seen.add(values)) out.add(values);
        }
        return out;
    }

    /** 每個參數的合法值，基準列的值排第一個；只有一個值的參數不算（固定用基準值）。值多的參數排前面（IPOG 的順序）。 */
    private static List<Factor> factors(SwaggerSpec.Endpoint ep, Map<String, String> base) {
        List<Factor> out = new ArrayList<>();
        for (ParamConstraint p : ParamRowValidator.rowParams(ep)) {
            if (!"body".equals(p.in) && !"query".equals(p.in)) continue;
            Set<String> values = new LinkedHashSet<>();
            if (base.get(p.name) != null) values.add(base.get(p.name));
            for (ParamCandidateFinder.Candidate c : ParamCandidateFinder.forClass(p, TestRow.POSITIVE))
                if (!SpecialValues.isToken(c.value())) values.add(c.value());
            if (values.size() > 1) out.add(new Factor(p.name, new ArrayList<>(values)));
        }
        out.sort((a, b) -> Integer.compare(b.values.size(), a.values.size()));
        return out;
    }

    private static List<String[]> all(List<Factor> factors) {
        long total = 1;
        for (Factor f : factors) {
            total *= f.values.size();
            if (total > MAX_ALL) return null;
        }
        List<String[]> out = new ArrayList<>();
        out.add(new String[factors.size()]);
        for (int i = 0; i < factors.size(); i++) {
            List<String[]> next = new ArrayList<>();
            for (String[] t : out)
                for (String v : factors.get(i).values) {
                    String[] c = t.clone();
                    c[i] = v;
                    next.add(c);
                }
            out = next;
        }
        return out;
    }

    /** IPOG：先放前兩個參數的全部組合，之後每加一個參數，先橫向填值涵蓋最多新的兩兩組合，涵蓋不到的再縱向加列。 */
    static List<String[]> pairwise(List<Factor> factors) {
        int n = factors.size();
        List<String[]> tests = new ArrayList<>();
        if (n == 0) return tests;
        if (n == 1) {
            for (String v : factors.get(0).values) tests.add(new String[]{v});
            return tests;
        }
        for (String a : factors.get(0).values)
            for (String b : factors.get(1).values) {
                String[] t = new String[n];
                t[0] = a;
                t[1] = b;
                tests.add(t);
            }
        for (int k = 2; k < n; k++) {
            Set<String> uncovered = new LinkedHashSet<>();
            for (int i = 0; i < k; i++)
                for (String vi : factors.get(i).values)
                    for (String vk : factors.get(k).values) uncovered.add(pair(i, vi, vk));
            // 橫向：每一列選涵蓋最多新組合的值
            for (String[] t : tests) {
                String best = factors.get(k).values.get(0);
                int bestCount = -1;
                for (String vk : factors.get(k).values) {
                    int count = 0;
                    for (int i = 0; i < k; i++) if (t[i] != null && uncovered.contains(pair(i, t[i], vk))) count++;
                    if (count > bestCount) {
                        bestCount = count;
                        best = vk;
                    }
                }
                t[k] = best;
                for (int i = 0; i < k; i++) if (t[i] != null) uncovered.remove(pair(i, t[i], best));
            }
            // 縱向：還沒涵蓋的組合，先填進還沒決定值的列，沒有就加新的一列
            for (int i = 0; i < k; i++) {
                for (String vi : factors.get(i).values) {
                    for (String vk : factors.get(k).values) {
                        if (!uncovered.contains(pair(i, vi, vk))) continue;
                        String[] target = null;
                        for (String[] t : tests) if (vk.equals(t[k]) && t[i] == null) { target = t; break; }
                        if (target == null) {
                            target = new String[n];
                            target[k] = vk;
                            tests.add(target);
                        }
                        target[i] = vi;
                        for (int j = 0; j < k; j++) if (target[j] != null) uncovered.remove(pair(j, target[j], vk));
                    }
                }
            }
        }
        return tests;
    }

    private static String pair(int i, String vi, String vk) {
        return i + "\u0000" + vi + "\u0000" + vk;
    }
}
