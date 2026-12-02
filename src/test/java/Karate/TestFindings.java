package Karate;

import Karate.tools.KarateExecutor;
import Karate.tools.KarateLogDigest;

import static org.junit.jupiter.api.Assertions.*;

/** 預期來自規則，所以 API 沒有拒絕時測試本來就會失敗：這是測試找到的問題，不是腳本的錯。 */
final class TestFindings {

    private TestFindings() {}

    /** 失敗的列都只能是「預期拒絕，API 卻接受」；腳本錯誤或預期接受卻被拒絕都不行。 */
    static void onlyRejectionsTheApiDidNotMake(KarateExecutor.ExecutionResult run) {
        for (KarateExecutor.ScenarioRecord r : run.getScenarioRecords()) {
            if (r.isPassed() || r.isSkipped()) continue;
            Integer actual = r.getActualStatus();
            boolean expectedRejection = !r.getAssertedStatusCodes().isEmpty() && r.getAssertedStatusCodes().stream().allMatch(c -> c >= 400);
            assertTrue(expectedRejection && actual != null && actual >= 200 && actual < 300,
                    r.getName() + " " + r.getExampleData() + " 實際 " + actual + "\n" + KarateLogDigest.from(run).toPromptText(3000));
        }
    }
}
