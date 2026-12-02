package Karate.tools;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/**
 * ParameterValueQLearner v1.0
 *
 * ════════════════════════════════════════════════════════════════════════════
 * 功能：對「Swagger 沒有明確約束的參數」，用 tabular Q-learning 決定該用
 *       哪個變異運算子（MutationOperators）產生候選值，並根據 HttpProbe
 *       真實驗證結果算 reward，持續累積、跨次生成都能複用。
 *
 * 設計原則（對應設計討論的結論）：
 *   - State  = (endpoint, 參數名稱)
 *   - Action = 變異運算子名稱（來自 MutationOperators）
 *   - Reward = 新奇度：這次驗證結果的 (endpoint, 參數, 狀態碼) 組合，
 *              是不是第一次出現。第一次出現給高分，重複出現給低分／負分，
 *              讓系統自然學會避開已經驗證過、沒有新資訊的嘗試。
 *   - 不處理「操作順序」（那是 OdgTopologicalSorter 的確定性演算法負責）
 *   - 不處理「有 Swagger 約束的參數」（那些直接用 Swagger 定義的值，
 *     完全不會進到這支類別）
 *   - Q-table 用 JSON 檔案持久化，讓經驗可以跨次生成任務累積
 * ════════════════════════════════════════════════════════════════════════════
 */
public class ParameterValueQLearner {

    private final double alpha;    // 學習率
    private final double epsilon;  // 探索率
    private final Random random = new Random();

    // stateKey -> (operatorName -> Q值)
    private final Map<String, Map<String, Double>> qTable = new LinkedHashMap<>();
    // 記錄已經出現過的 (endpoint, param, statusCode) 組合，用來算新奇度 reward
    private final Set<String> seenOutcomes = new HashSet<>();

    public ParameterValueQLearner() {
        this(0.3, 0.15);
    }

    public ParameterValueQLearner(double alpha, double epsilon) {
        this.alpha = alpha;
        this.epsilon = epsilon;
    }

    // ════════════════════════════════════════════════════════════════════════
    // State key 組成
    // ════════════════════════════════════════════════════════════════════════

    public static String stateKey(String endpointKey, String paramName) {
        return endpointKey + "::" + paramName;
    }

    private static String outcomeKey(String endpointKey, String paramName, int statusCode) {
        return endpointKey + "::" + paramName + "::" + statusCode;
    }

    // ════════════════════════════════════════════════════════════════════════
    // epsilon-greedy 選擇變異運算子
    // ════════════════════════════════════════════════════════════════════════

    public String selectOperator(String endpointKey, String paramName) {
        String state = stateKey(endpointKey, paramName);
        Map<String, Double> scores = qTable.computeIfAbsent(state, k -> initScores());

        if (random.nextDouble() < epsilon) {
            List<String> names = new ArrayList<>(MutationOperators.operatorNames());
            return names.get(random.nextInt(names.size()));
        }

        return scores.entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse(MutationOperators.operatorNames().iterator().next());
    }

    private Map<String, Double> initScores() {
        Map<String, Double> scores = new LinkedHashMap<>();
        for (String op : MutationOperators.operatorNames()) scores.put(op, 0.0);
        return scores;
    }

    // ════════════════════════════════════════════════════════════════════════
    // Reward 計算（新奇度）+ Q-table 更新
    // ════════════════════════════════════════════════════════════════════════

    /**
     * @param endpointKey 例如 "POST /users"
     * @param paramName   參數名稱
     * @param statusCode  HttpProbeValidator 真實探測回來的狀態碼；-1 代表探測失敗
     *                    （連線失敗，或候選值造成 URL 本身就不合法）
     * @return 這次的 reward
     */
    public double computeReward(String endpointKey, String paramName, int statusCode) {
        // ✅ 修正 Bug2：-1（探測失敗/URL格式錯誤）不是「新發現」，
        //    是系統性失敗訊號，必須跟正常狀態碼分開處理，否則第一次遇到 -1
        //    會被誤判成「挖到新東西」給高分，反而讓 Q-table 學到錯誤結論
        //    （之前的版本沒有特別處理這個情況，導致同一種格式錯誤被連續
        //    誤判成有價值的新發現）。
        if (statusCode == -1) {
            return -0.5;
        }
        String outcome = outcomeKey(endpointKey, paramName, statusCode);
        if (seenOutcomes.add(outcome)) {
            return 1.0;   // 第一次出現這個組合，代表挖到新資訊
        }
        return -0.1;      // 重複發現，輕微懲罰
    }

    /** 每次探測完立即呼叫，不要累積多輪才批次更新 */
    public void update(String endpointKey, String paramName, String operatorName, double reward) {
        String state = stateKey(endpointKey, paramName);
        Map<String, Double> scores = qTable.computeIfAbsent(state, k -> initScores());
        double oldValue = scores.getOrDefault(operatorName, 0.0);
        double newValue = oldValue + alpha * (reward - oldValue);
        scores.put(operatorName, newValue);
    }

    /**
     * 一輪完整流程的便利方法：選運算子 → 呼叫外部提供的探測函式 → 算 reward → 更新。
     * probeFunction 傳入變異後的候選值，回傳真實狀態碼（接你的 HttpProbeValidator）。
     */
    public RoundResult runOneRound(String endpointKey, String paramName, String seedValue,
                                   java.util.function.Function<String, Integer> probeFunction) {
        String operator = selectOperator(endpointKey, paramName);
        String candidateValue = MutationOperators.apply(operator, seedValue);
        int statusCode = probeFunction.apply(candidateValue);
        double reward = computeReward(endpointKey, paramName, statusCode);
        update(endpointKey, paramName, operator, reward);
        return new RoundResult(operator, candidateValue, statusCode, reward);
    }

    public static class RoundResult {
        public final String operatorName;
        public final String candidateValue;
        public final int statusCode;
        public final double reward;

        public RoundResult(String operatorName, String candidateValue, int statusCode, double reward) {
            this.operatorName = operatorName;
            this.candidateValue = candidateValue;
            this.statusCode = statusCode;
            this.reward = reward;
        }
    }

    /** 查詢目前某個 (endpoint, param) 學到的最佳運算子，供下次生成前優先使用 */
    public Optional<String> getBestOperator(String endpointKey, String paramName) {
        String state = stateKey(endpointKey, paramName);
        Map<String, Double> scores = qTable.get(state);
        if (scores == null) return Optional.empty();
        return scores.entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey);
    }

    // ════════════════════════════════════════════════════════════════════════
    // 持久化：存成 JSON 檔案，跨次生成任務累積經驗
    // ════════════════════════════════════════════════════════════════════════

    public void saveToFile(String path) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n  \"qTable\": {\n");
        int i = 0;
        for (Map.Entry<String, Map<String, Double>> entry : qTable.entrySet()) {
            sb.append("    \"").append(escapeJson(entry.getKey())).append("\": {");
            int j = 0;
            for (Map.Entry<String, Double> inner : entry.getValue().entrySet()) {
                sb.append("\"").append(inner.getKey()).append("\": ").append(inner.getValue());
                if (++j < entry.getValue().size()) sb.append(", ");
            }
            sb.append("}");
            if (++i < qTable.size()) sb.append(",");
            sb.append("\n");
        }
        sb.append("  },\n  \"seenOutcomes\": [\n");
        int k = 0;
        for (String outcome : seenOutcomes) {
            sb.append("    \"").append(escapeJson(outcome)).append("\"");
            if (++k < seenOutcomes.size()) sb.append(",");
            sb.append("\n");
        }
        sb.append("  ]\n}\n");

        Files.write(Paths.get(path), sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    public static ParameterValueQLearner loadFromFile(String path, double alpha, double epsilon)
            throws IOException {
        ParameterValueQLearner learner = new ParameterValueQLearner(alpha, epsilon);
        if (!Files.exists(Paths.get(path))) return learner;

        String content = new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8);

        // 解析 qTable 區塊
        Matcher stateM = Pattern.compile(
                "\"([^\"]+::[^\"]+)\"\\s*:\\s*\\{([^}]*)\\}").matcher(content);
        while (stateM.find()) {
            String state = stateM.group(1);
            String inner = stateM.group(2);
            Map<String, Double> scores = new LinkedHashMap<>();
            Matcher scoreM = Pattern.compile("\"([^\"]+)\"\\s*:\\s*(-?[0-9.]+)").matcher(inner);
            while (scoreM.find()) {
                scores.put(scoreM.group(1), Double.parseDouble(scoreM.group(2)));
            }
            if (!scores.isEmpty()) learner.qTable.put(state, scores);
        }

        // 解析 seenOutcomes 區塊
        int outcomesStart = content.indexOf("\"seenOutcomes\"");
        if (outcomesStart >= 0) {
            String tail = content.substring(outcomesStart);
            Matcher outcomeM = Pattern.compile("\"([^\"]+::[^\"]+::\\d+)\"").matcher(tail);
            while (outcomeM.find()) {
                learner.seenOutcomes.add(outcomeM.group(1));
            }
        }

        return learner;
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    // 方便除錯：印出目前整個 Q-table
    public void printSummary() {
        System.out.println("=== ParameterValueQLearner Q-table 摘要 ===");
        for (Map.Entry<String, Map<String, Double>> entry : qTable.entrySet()) {
            String best = entry.getValue().entrySet().stream()
                    .max(Map.Entry.comparingByValue())
                    .map(Map.Entry::getKey).orElse("?");
            System.out.println("  " + entry.getKey() + " → 最佳運算子：" + best);
        }
        System.out.println("  已累積獨特發現組合數：" + seenOutcomes.size());
    }
}