package Karate;

import FileChooser.MultiFileChooser.FileData;
import Karate.tools.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 一次執行（run）專用的狀態。
 * 每次 KarateGeneratorGPT.execute 建立一個，不再把這些狀態放在單例的欄位上，
 * 這樣之後 A 線 / B 線並行、或多個使用者同時執行時才不會互相覆蓋。
 */
public final class RunContext {

    public final String runId = "run_" + UUID.randomUUID().toString().substring(0, 8);
    public final long startTime = System.currentTimeMillis();

    // ── 輸入（執行期間不變）──
    public final String mode;
    public final List<FileData> files;
    public final boolean interactive;
    public final String sessionId;
    public final int maxQuestions;

    /** B 線用真實 API 確認過的、Swagger 以外的參數 */
    public List<Karate.tools.DeclaredParam> confirmedParams = List.of();

    // ── 會在流程中被更新 ──
    /** Stage 1.5 問答之後會被換成合併後的 prompt */
    public String customPrompt;

    // ── 原本散落在單例上的狀態 ──
    /** 原 versionManager */
    public final VersionManager versions = new VersionManager();
    /** 原 regexAnalysisResult（步驟 1 的操作分析結果） */
    public ApiOperationExtractor.ApiAnalysisResult regexAnalysis;
    /** B 線問答之後產生的合併 prompt。B 線不直接改 customPrompt（A 線同時在讀），A、B 都結束後才套用。 */
    public volatile String paramPrompt;
    /** 合併時的警告，Agent 2 追蹤失敗原因時參考 */
    public List<String> mergeNotes = List.of();
    /** B 線判過、只寫報告的值，合併後沿用 */
    public List<Karate.agent.ParamRepairStage.Known> paramVerdicts = List.of();
    /** 合併線的判決紀錄：外層每一輪只判新的失敗 */
    public final java.util.Map<String, Karate.agent.Verdict> mergedVerdicts = new java.util.HashMap<>();
    /** B 線每個端點真的被 API 接受的基準列；精簡合併時補值用 */
    public volatile java.util.Map<String, java.util.Map<String, String>> paramBases = java.util.Map.of();
    /** B 線每個端點全部的基準列（MBCC 有好幾個，第一個和 paramBases 一樣）；分等級時每一列和它自己的基準列比 */
    public volatile java.util.Map<String, java.util.List<java.util.Map<String, String>>> paramBaseSets = java.util.Map.of();
    /** 基準列的成功回應是快取給的端點：分等級時當成基準列未確認 */
    public volatile java.util.Set<String> cachedBases = java.util.Set.of();
    /** 微服務：參照的資料在別的服務，那邊現在真的存在的值；單一服務時是空的。 */
    public volatile java.util.List<Karate.micro.RelatedValues.Source> relatedValues = java.util.List.of();
    /** 存檔的內容和檔案（存檔失敗時檔案是 null），給微服務直接拿這一次的結果，不用去資料夾找最新的。 */
    public volatile String savedScript;
    public volatile java.nio.file.Path savedFile;
    /** B 線產生、還沒驗證完的參數表；B 線逾時的時候還有東西可以用 */
    public volatile Karate.tools.ParamTable generatedParams;
    /** B 線 HTTP 驗證完的參數表；分等級時用來認出依賴的列 */
    public volatile Karate.tools.ParamTable verifiedParams;
    /** B 線找到的參數依賴和驗證結果；存檔時寫進腳本開頭的註解 */
    public volatile List<java.util.Map<String, Object>> dependencyChecks = List.of();
    /** Stage 2 最後一次探測剩下的 mismatch；存檔時直接沿用，不再重跑 Karate。null = 沒探測過。 */
    public volatile List<HttpProbeValidator.ProbeResult> lastProbeMismatches;
    /** 原 lastKarateScriptErrors（最近一次 runProbe 偵測到的腳本本身錯誤） */
    public List<String> scriptErrors = new ArrayList<>();
    /** 最近一次 Karate 執行整理好的 log；修復 Agent 讀這份，不必看原始輸出。null = 還沒用 Karate 跑過。 */
    public volatile KarateLogDigest lastDigest;
    /** 最近一次 Karate 執行的逐列結果，程式修復用。 */
    public volatile List<KarateExecutor.ScenarioRecord> lastRecords = new ArrayList<>();
    /** 消融實驗的指標 */
    public final RunMetrics metrics = new RunMetrics();

    public RunContext(String mode, List<FileData> files,
                      String customPrompt, boolean interactive, String sessionId, int maxQuestions) {
        this.mode = mode;
        this.files = files == null ? new ArrayList<>() : new ArrayList<>(files);
        this.customPrompt = customPrompt;
        this.interactive = interactive;
        this.sessionId = sessionId == null ? "" : sessionId;
        this.maxQuestions = maxQuestions;
    }
}