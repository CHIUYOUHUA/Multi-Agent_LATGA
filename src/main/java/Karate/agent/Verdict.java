package Karate.agent;

import java.util.Set;

/**
 * 偵錯 Agent 的判決：這個失敗屬於哪一類、依據是什麼、下一步交給誰。
 *
 * @param line        哪一條線判的
 * @param failureKey  對應的 Failure.key
 * @param category    這條線 allowed() 裡的一個分類，判斷不了是 NEEDS_HUMAN
 * @param reason      理由
 * @param evidence    證據：一定要來自輸入，不能是模型編的
 * @param instruction 修復建議
 * @param route       下一步
 * @param decidedBy   rule（規則表）/ llm / program（後驗證改判）/ reuse（沿用之前的判決）
 * @param tool        建議用的工具；沒有對應的工具是 null
 */
public record Verdict(Line line, String failureKey, String category, String reason, String evidence,
                      String instruction, Route route, String decidedBy, String tool) {

    public static final String NEEDS_HUMAN = "NEEDS_HUMAN";

    public Verdict(Line line, String failureKey, String category, String reason, String evidence,
                   String instruction, Route route, String decidedBy) {
        this(line, failureKey, category, reason, evidence, instruction, route, decidedBy, null);
    }

    public enum Line {
        /** A 線：語法診斷 */
        SKELETON(Set.of("SYNTAX", "PLACEHOLDER", "ASSERTION", "STRUCTURE", "PATH")),
        /** B 線：錯誤判讀 */
        PARAM(Set.of("PARAM_WRONG", "SPEC_WRONG", "SPEC_UNDEFINED", "API_BUG", "ENV")),
        /** 合併線：錯誤原因追蹤 */
        MERGED(Set.of("MERGE", "SKELETON", "PARAM", "SCRIPT", "SPEC", "API", "ENV", "DATA_STATE"));

        private final Set<String> categories;

        Line(Set<String> categories) {
            this.categories = categories;
        }

        public Set<String> allowed() {
            return categories;
        }
    }

    public enum Route {
        SYNTAX_REPAIR, PARAM_REPAIR, SCRIPT_REPAIR,
        /** 只寫進報告，不改腳本 */
        SPEC_REPORT, DEFECT_REPORT,
        /** 環境問題，重試一次 */
        RETRY,
        HUMAN
    }

    static Route routeOf(Line line, String category) {
        if (NEEDS_HUMAN.equals(category)) return Route.HUMAN;
        return switch (line) {
            case SKELETON -> Route.SYNTAX_REPAIR;
            case PARAM -> switch (category) {
                case "PARAM_WRONG" -> Route.PARAM_REPAIR;
                case "SPEC_WRONG", "SPEC_UNDEFINED" -> Route.SPEC_REPORT;
                case "API_BUG" -> Route.DEFECT_REPORT;
                default -> Route.RETRY;
            };
            case MERGED -> switch (category) {
                case "MERGE", "SKELETON", "PARAM", "SCRIPT" -> Route.SCRIPT_REPAIR;
                case "SPEC", "DATA_STATE" -> Route.SPEC_REPORT;
                case "API" -> Route.DEFECT_REPORT;
                default -> Route.RETRY;
            };
        };
    }
}
