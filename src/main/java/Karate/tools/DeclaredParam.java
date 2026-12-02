package Karate.tools;

import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;

import java.util.List;

/**
 * Agent 認為 Swagger 沒寫或寫錯的參數。只是提案：B 線用真實 API 確認它存在之後才會進腳本和指標。
 *
 * @param endpointKey "POST /things"
 * @param param       參數和約束，測試值由 ParamCandidateFinder 依同一套規則產生
 * @param replaces    Swagger 裡被它取代的參數名稱（寫錯名稱或約束時）；沒有是 null
 * @param evidence    提案時的依據（Agent 寫的）或確認時的依據（程式寫的）
 * @param agentRows   Agent 為這個參數送出的列，已經照正負向規則檢查過；參數確認存在才會留下
 */
public record DeclaredParam(String endpointKey, ParamConstraint param, String replaces, String evidence, List<TestRow> agentRows) {

    public DeclaredParam(String endpointKey, ParamConstraint param, String replaces, String evidence) {
        this(endpointKey, param, replaces, evidence, List.of());
    }
}
