package Karate.tools;

import Prompts.PromptLibrary;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Scenario LLM Fixer v3.5
 *
 * ============================================================================
 * v3.5（本次）：修正 Rule 0 path 寫法，與 KarataSyntaxDetector 規則一致
 *   [OK] Rule 0  統一教 LLM 用單引號嵌入式寫法 path '/prefix/<paramA>'
 *              原版 Rule 0 同時列出嵌入式和拼接式兩種「正確」寫法，
 *              但 KarataSyntaxDetector 只認嵌入式（path '/<param>'），
 *              造成 LLM 用拼接式 → Detector 報錯 → 反覆修來修去的死循環。
 *              修正後只保留嵌入式，明確禁止所有拼接式寫法。
 * ============================================================================
 */
public class ScenarioLLMFixer {

    private final ChatModel chatModel;

    public ScenarioLLMFixer(ChatModel chatModel) {
        this.chatModel = chatModel;
    }

    // ========================================================================
    // 舊版介面保留（向下相容）
    // ========================================================================

    public String fixProblematicScenarios(
            Map<String, String> correctScenarios,
            Map<String, String> errorScenarios,
            Map<String, List<String>> problemsByScenario,
            String swaggerContent,
            String background) {

        return fixProblematicScenarios(
                correctScenarios, errorScenarios,
                problemsByScenario, swaggerContent,
                background, null
        );
    }

    // ========================================================================
    // 新版介面（多接收原始順序：Scenario 之間可能有 POST → GET → DELETE 的先後關係）
    // ========================================================================

    /** @param originalOrder 所有 Scenario 名稱的原始順序；null = 正確的在前、修正的在後 */
    public String fixProblematicScenarios(
            Map<String, String> correctScenarios,
            Map<String, String> errorScenarios,
            Map<String, List<String>> problemsByScenario,
            String swaggerContent,
            String background,
            List<String> originalOrder) {

        Map<String, List<String>> examplesComments = new LinkedHashMap<>();
        extractExamplesComments(correctScenarios, examplesComments);
        extractExamplesComments(errorScenarios, examplesComments);

        Map<String, String> fixedScenarios = new LinkedHashMap<>();
        if (!errorScenarios.isEmpty()) {
            String prompt = buildFixPrompt(correctScenarios, errorScenarios, problemsByScenario, swaggerContent);
            try {
                ChatResponse response = chatModel.call(new Prompt(prompt));
                String llmOutput = response.getResult().getOutput().getText();
                fixedScenarios = parseLLMFixedScenarios(llmOutput, errorScenarios);
            } catch (Exception e) {
                System.err.println("     [X] LLM 修正失敗: " + e.getMessage());
                fixedScenarios = errorScenarios;
            }
        }

        return assembleCompleteFeature(background, correctScenarios, fixedScenarios,
                originalOrder, examplesComments);
    }

    // ========================================================================
    // 提取 / 恢復 Examples 表格欄位的註解
    // ========================================================================

    private void extractExamplesComments(Map<String, String> scenarios,
                                         Map<String, List<String>> examplesComments) {
        for (Map.Entry<String, String> entry : scenarios.entrySet()) {
            String scenarioName = entry.getKey();
            String content = entry.getValue();
            List<String> comments = new ArrayList<>();
            String[] lines = content.split("\\R");
            boolean inExamples = false;

            for (String line : lines) {
                String trimmed = line.trim();
                if (trimmed.startsWith("Examples:")) {
                    inExamples = true;
                    continue;
                }
                if (inExamples && !trimmed.isEmpty() &&
                        !trimmed.startsWith("|") && !trimmed.startsWith("#")) {
                    inExamples = false;
                }
                if (inExamples && trimmed.startsWith("|") && trimmed.contains("#")) {
                    int lastPipe = line.lastIndexOf("|");
                    int hashPos = line.indexOf("#", lastPipe);
                    if (hashPos > lastPipe) {
                        comments.add(line.substring(hashPos).trim());
                    }
                }
            }

            if (!comments.isEmpty()) {
                examplesComments.put(scenarioName, comments);
            }
        }
    }

    private String assembleCompleteFeature(
            String background,
            Map<String, String> correctScenarios,
            Map<String, String> fixedScenarios,
            List<String> originalOrder,
            Map<String, List<String>> examplesComments) {

        StringBuilder result = new StringBuilder();

        // extractBackground 回傳的是步驟內容，不含 Background: 這行，少了它步驟會變成 Feature 的說明文字
        if (background != null && !background.trim().isEmpty()) {
            result.append("Background:\n");
            for (String line : background.split("\\R")) {
                if (!line.trim().isEmpty()) result.append("    ").append(line.trim()).append("\n");
            }
            result.append("\n");
        }

        Map<String, String> all = new LinkedHashMap<>(correctScenarios);
        all.putAll(fixedScenarios);

        List<String> names = new ArrayList<>();
        if (originalOrder != null) {
            for (String n : originalOrder) if (all.containsKey(n)) names.add(n);
        }
        for (String n : all.keySet()) if (!names.contains(n)) names.add(n);

        for (String name : names) {
            String content = all.get(name);
            if (examplesComments.containsKey(name)) {
                content = restoreExamplesComments(content, examplesComments.get(name));
            }
            result.append(content.trim()).append("\n\n");
        }

        return result.toString().trim();
    }

    private String restoreExamplesComments(String content, List<String> comments) {
        String[] lines = content.split("\\R");
        StringBuilder result = new StringBuilder();
        boolean inExamples = false;
        int commentIndex = 0;
        boolean headerPassed = false;

        for (String line : lines) {
            String trimmed = line.trim();

            if (trimmed.startsWith("Examples:")) {
                inExamples = true;
                headerPassed = false;
                result.append(line).append("\n");
                continue;
            }

            if (inExamples && !trimmed.isEmpty() &&
                    !trimmed.startsWith("|") && !trimmed.startsWith("#")) {
                inExamples = false;
            }

            if (inExamples && trimmed.startsWith("|")) {
                if (!headerPassed) {
                    headerPassed = true;
                    result.append(line).append("\n");
                } else {
                    String newLine = line;
                    int lastPipe = line.lastIndexOf("|");
                    int hashPos = line.indexOf("#", lastPipe);
                    if (hashPos > lastPipe) {
                        newLine = line.substring(0, hashPos).stripTrailing();
                    }
                    if (commentIndex < comments.size()) {
                        newLine = String.format("%-50s  %s", newLine, comments.get(commentIndex));
                        commentIndex++;
                    }
                    result.append(newLine).append("\n");
                }
            } else {
                result.append(line).append("\n");
            }
        }

        return result.toString();
    }

    // ========================================================================
    // Prompt 建構
    // ========================================================================

    private String buildFixPrompt(
            Map<String, String> correctScenarios,
            Map<String, String> errorScenarios,
            Map<String, List<String>> problemsByScenario,
            String swaggerContent) {

        StringBuilder prompt = new StringBuilder();

        // ── 注入各 errorScenario 的 Examples 原始行數，供 LLM 參考 ──────────
        prompt.append(PromptLibrary.get("karate/scenario_fix", "part01"));
        for (Map.Entry<String, String> entry : errorScenarios.entrySet()) {
            int rowCount = countExamplesDataRows(entry.getValue());
            if (rowCount > 0) {
                prompt.append(PromptLibrary.render("karate/scenario_fix", "part02", "value1", entry.getKey(), "rowCount", rowCount));
            }
        }
        prompt.append(PromptLibrary.get("karate/scenario_fix", "part03"));

        for (Map.Entry<String, List<String>> entry : problemsByScenario.entrySet()) {
            if (!entry.getValue().isEmpty()) {
                prompt.append(PromptLibrary.render("karate/scenario_fix", "part04", "value1", entry.getKey()));
                for (String problem : entry.getValue()) {
                    prompt.append(PromptLibrary.render("karate/scenario_fix", "part05", "problem", problem));
                }
            }
        }

        if (!correctScenarios.isEmpty()) {
            prompt.append(PromptLibrary.render("karate/scenario_fix", "part06", "value1", correctScenarios.values().iterator().next()));
        }

        if (swaggerContent != null && !swaggerContent.trim().isEmpty()) {
            prompt.append(PromptLibrary.render("karate/scenario_fix", "part07", "value1", swaggerContent.substring(0, Math.min(5000, swaggerContent.length()))));
            if (swaggerContent.length() > 5000) prompt.append(PromptLibrary.get("karate/scenario_fix", "part08"));
            prompt.append(PromptLibrary.get("karate/scenario_fix", "part09"));
        }

        prompt.append(PromptLibrary.get("karate/scenario_fix", "part10"));
        for (Map.Entry<String, String> entry : errorScenarios.entrySet()) {
            prompt.append(PromptLibrary.render("karate/scenario_fix", "part11", "value1", entry.getKey(), "value2", entry.getValue().trim()));
        }

        prompt.append(PromptLibrary.render("karate/scenario_fix", "part12", "value1", buildFixingRules()));

        return prompt.toString();
    }

    // ========================================================================
    // v3.5：修正規則（Rule 0 統一為嵌入式寫法）
    // ========================================================================

    private String buildFixingRules() {
        return PromptLibrary.get("karate/scenario_fix_rules", "part01");
    }

    // ========================================================================
    // 輔助：計算 Scenario 內 Examples 的資料行數（不含 header 行）
    // ========================================================================

    private int countExamplesDataRows(String scenarioContent) {
        if (scenarioContent == null || scenarioContent.isEmpty()) return 0;
        String[] lines = scenarioContent.split("\\R");
        boolean inExamples = false;
        boolean headerPassed = false;
        int count = 0;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("Examples:")) {
                inExamples = true;
                headerPassed = false;
                continue;
            }
            if (inExamples) {
                if (trimmed.isEmpty() || (!trimmed.startsWith("|") && !trimmed.startsWith("#"))) {
                    inExamples = false;
                    continue;
                }
                if (trimmed.startsWith("|")) {
                    if (!headerPassed) {
                        headerPassed = true; // 第一個 | 行是 header
                    } else {
                        count++;
                    }
                }
            }
        }
        return count;
    }

    // ========================================================================
    // LLM 輸出解析
    // ========================================================================

    private Map<String, String> parseLLMFixedScenarios(String llmOutput, Map<String, String> originals) {
        Map<String, String> fixed = new LinkedHashMap<>();
        if (llmOutput == null) llmOutput = "";
        llmOutput = llmOutput.replaceAll("(?m)^\\s*```.*$\\n?", "")
                .replaceAll("(?m)^##\\s+.*$\\n?", "");

        String[] parts = llmOutput.split("(?m)(?=^\\s*Scenario(?:\\s+Outline)?:)");
        Pattern namePattern = Pattern.compile("^\\s*Scenario(?:\\s+Outline)?:\\s*(.+)", Pattern.MULTILINE);

        for (String part : parts) {
            String trimmed = part.trim();
            Matcher nameMatcher = namePattern.matcher(trimmed);
            if (trimmed.isEmpty() || !nameMatcher.find()) continue;

            String scenarioName = nameMatcher.group(1).trim();
            String original = originals.get(scenarioName);
            if (original == null) {
                System.out.printf("     [⚠] LLM 回傳了不在清單裡的 Scenario '%s'，略過%n", scenarioName);
                continue;
            }
            // ── Examples 行數守衛：若 LLM 縮減了資料行數，退回原始版本 ──
            int origRows = countExamplesDataRows(original);
            int fixedRows = countExamplesDataRows(trimmed);
            if (origRows > 0 && fixedRows < origRows) {
                System.out.printf("     [⚠ 行數守衛] Scenario '%s'：LLM 縮減了 Examples（%d → %d 行），已 fallback 回原始版本%n",
                        scenarioName, origRows, fixedRows);
                fixed.put(scenarioName, original);
                continue;
            }
            fixed.put(scenarioName, trimmed);
        }

        // LLM 漏掉的 Scenario 保留原樣：修不好頂多還是原本的錯，不能讓測試案例憑空消失
        for (Map.Entry<String, String> e : originals.entrySet()) {
            if (!fixed.containsKey(e.getKey())) {
                System.out.printf("     [⚠] LLM 沒有回傳 Scenario '%s'，保留原始版本%n", e.getKey());
                fixed.put(e.getKey(), e.getValue());
            }
        }
        return fixed;
    }
}