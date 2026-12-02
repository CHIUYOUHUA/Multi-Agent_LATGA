package Karate.tools;

import java.util.*;

/**
 * KarateCoverageReporter
 *
 * 分析生成的 Karate 腳本覆蓋了哪些 Swagger 端點，並在最終 log 中顯示：
 *   - Swagger 端點總數
 *   - 已覆蓋的端點數
 *   - 每個已覆蓋的端點清單（METHOD /path）
 *   - 尚未覆蓋的端點清單（若有）
 *   - 覆蓋率百分比
 *
 * 支援 JSON（OpenAPI 3.x / Swagger 2.x）與 YAML 格式的 Swagger 規格。
 */
public class KarateCoverageReporter {

    // ── 回傳值物件 ──────────────────────────────────────────────────────────

    public static class CoverageReport {
        /** Swagger 中定義的所有端點（METHOD /path），依解析順序排列 */
        public final List<String> swaggerEndpoints;
        /** Karate 腳本中有被覆蓋到的端點 */
        public final List<String> coveredEndpoints;
        /** Karate 腳本中尚未覆蓋的端點 */
        public final List<String> missingEndpoints;

        public CoverageReport(List<String> swaggerEndpoints,
                              List<String> coveredEndpoints,
                              List<String> missingEndpoints) {
            this.swaggerEndpoints = Collections.unmodifiableList(swaggerEndpoints);
            this.coveredEndpoints  = Collections.unmodifiableList(coveredEndpoints);
            this.missingEndpoints  = Collections.unmodifiableList(missingEndpoints);
        }

        public int totalCount()    { return swaggerEndpoints.size(); }
        public int coveredCount()  { return coveredEndpoints.size(); }
        public int missingCount()  { return missingEndpoints.size(); }

        public double coveragePercentage() {
            if (totalCount() == 0) return 0.0;
            return (coveredCount() * 100.0) / totalCount();
        }
    }

    // ── 主要分析方法 ────────────────────────────────────────────────────────

    /**
     * 執行覆蓋率分析並將結果直接印出至 stdout。
     *
     * @param karateScript  最終生成的 Karate feature 腳本內容
     * @param swaggerContent Swagger / OpenAPI 規格內容（JSON 或 YAML）
     * @return CoverageReport 物件，呼叫端可再自行使用
     */
    public CoverageReport analyzeAndPrint(String karateScript, String swaggerContent) {
        CoverageReport report = analyze(karateScript, swaggerContent);
        printReport(report);
        return report;
    }

    /**
     * 純分析，不印出任何 log。
     */
    public CoverageReport analyze(String karateScript, String swaggerContent) {
        SwaggerSpec spec = SwaggerSpec.parse(swaggerContent);
        List<String> swaggerEndpoints = new ArrayList<>(spec.endpointKeys());

        // 以腳本實際的呼叫為準：方法和整條路徑都要對得上，才算涵蓋這個端點
        Set<String> hit = new HashSet<>();
        for (ScriptCalls.Call call : ScriptCalls.parse(karateScript)) {
            SwaggerSpec.Endpoint ep = spec.matchEndpoint(call.method(), call.path());
            if (ep != null) hit.add(ep.key);
        }

        List<String> covered  = new ArrayList<>();
        List<String> missing  = new ArrayList<>();
        for (String ep : swaggerEndpoints) {
            if (hit.contains(ep)) {
                covered.add(ep);
            } else {
                missing.add(ep);
            }
        }

        return new CoverageReport(swaggerEndpoints, covered, missing);
    }

    // ── 印出報告 ────────────────────────────────────────────────────────────

    private void printReport(CoverageReport report) {
        String bar = "═".repeat(80);
        System.out.println("\n" + bar);
        System.out.println("[STEP 16] Endpoint coverage analysis");
        System.out.println(bar);

        if (report.totalCount() == 0) {
            System.out.println("  ⚠  無法從 Swagger 解析端點清單，跳過覆蓋率分析");
            System.out.println(bar);
            return;
        }

        // ── 統計摘要 ──────────────────────────────────────────────────────
        System.out.printf("  Swagger 端點總數  ：%d%n", report.totalCount());
        System.out.printf("  已覆蓋端點數      ：%d%n", report.coveredCount());
        System.out.printf("  未覆蓋端點數      ：%d%n", report.missingCount());
        System.out.printf("  覆蓋率            ：%.1f%%%n", report.coveragePercentage());

        // ── 已覆蓋端點清單 ────────────────────────────────────────────────
        if (LogRouter.VERBOSE) {
            System.out.println();
            System.out.println("  ✅ 已覆蓋的端點：");
            report.coveredEndpoints.forEach(ep -> System.out.println("      ✔  " + ep));
        }

        // ── 未覆蓋端點清單 ────────────────────────────────────────────────
        if (!report.missingEndpoints.isEmpty()) {
            System.out.println();
            System.out.println("  ❌ 尚未覆蓋的端點：");
            for (String ep : report.missingEndpoints) {
                System.out.println("      ✘  " + ep);
            }
        }

        // ── 覆蓋率評級 ────────────────────────────────────────────────────
        System.out.println();
        double pct = report.coveragePercentage();
        String grade;
        if      (pct >= 100.0) grade = "🏆 完整覆蓋（100%）";
        else if (pct >=  80.0) grade = "✅ 覆蓋率良好（≥80%）";
        else if (pct >=  50.0) grade = "⚠  覆蓋率偏低（50%~80%），建議補充測試";
        else                   grade = "❗ 覆蓋率不足（<50%），請確認腳本完整性";
        System.out.println("  " + grade);
        System.out.println(bar);
    }
}
