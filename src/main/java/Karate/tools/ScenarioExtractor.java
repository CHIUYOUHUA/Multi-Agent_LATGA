package Karate.tools;

import java.util.*;
import java.util.regex.*;

/**
 * ════════════════════════════════════════════════════════════════════════════
 * Scenario 提取器和組裝器 - Enhanced v2.0
 * ════════════════════════════════════════════════════════════════════════════
 *
 * 新增功能：
 * 1. 完整的註解保護機制（#001, #002 等識別碼）
 * 2. 多行註解支持（# Test ID, # Operation, # Description）
 * 3. 註解與 Scenario 的關聯追蹤
 * 4. 組裝時自動恢復註解
 */
public class ScenarioExtractor {

    /**
     * Scenario 資訊（增強版：包含註解）
     */
    public static class Scenario {
        private final int index;
        private final String name;
        private final int startLine;
        private final int endLine;
        private String content;
        private String comments;  // ✨ 新增：保存 Scenario 前的註解

        public Scenario(int index, String name, int startLine, int endLine, String content) {
            this(index, name, startLine, endLine, content, "");
        }

        public Scenario(int index, String name, int startLine, int endLine, String content, String comments) {
            this.index = index;
            this.name = name;
            this.startLine = startLine;
            this.endLine = endLine;
            this.content = content;
            this.comments = comments;
        }

        public int getIndex() { return index; }
        public String getName() { return name; }
        public int getStartLine() { return startLine; }
        public int getEndLine() { return endLine; }
        public String getContent() { return content; }
        public String getComments() { return comments; }
        public void setContent(String content) { this.content = content; }
        public void setComments(String comments) { this.comments = comments; }

        /**
         * ✨ 獲取完整內容（註解 + Scenario）
         */
        public String getFullContent() {
            if (comments == null || comments.trim().isEmpty()) {
                return content;
            }
            return comments + "\n" + content;
        }
    }

    /**
     * 分離結果
     */
    public static class SeparationResult {
        public final String featureLine;
        public final String background;
        public final List<Scenario> correctScenarios;
        public final List<Scenario> errorScenarios;

        public SeparationResult(String featureLine, String background,
                                List<Scenario> correctScenarios,
                                List<Scenario> errorScenarios) {
            this.featureLine = featureLine;
            this.background = background;
            this.correctScenarios = correctScenarios;
            this.errorScenarios = errorScenarios;
        }

        public int getTotalScenarios() {
            return correctScenarios.size() + errorScenarios.size();
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // ✨ 註解保護功能
    // ════════════════════════════════════════════════════════════════════════

    /**
     * ✨ 提取並保存所有 Scenario 的註解
     */
    public Map<String, String> extractComments(String karateScript) {
        Map<String, String> commentMap = new LinkedHashMap<>();
        String[] lines = karateScript.split("\\R");

        StringBuilder pendingComments = new StringBuilder();

        for (String line : lines) {
            String trimmed = line.trim();

            // 如果是註解行，累積
            if (trimmed.startsWith("#")) {
                pendingComments.append(line).append("\n");
            }
            // 如果是 Scenario 宣告，保存累積的註解
            else if (trimmed.startsWith("Scenario:") || trimmed.startsWith("Scenario Outline:")) {
                String scenarioName = extractScenarioName(trimmed);
                if (pendingComments.length() > 0) {
                    commentMap.put(scenarioName, pendingComments.toString().trim());
                    if (LogRouter.VERBOSE) System.out.println(String.format("   保存註解 for '%s': %d 字元",
                            scenarioName, pendingComments.length()));
                }
                pendingComments = new StringBuilder();
            }
            // 如果是非空非註解行（不是 Scenario），清空累積
            else if (!trimmed.isEmpty() && !trimmed.startsWith("Feature:") && !trimmed.startsWith("Background:")) {
                pendingComments = new StringBuilder();
            }
        }

        System.out.println(String.format("   共提取 %d 個 Scenario 的註解", commentMap.size()));
        return commentMap;
    }

    /**
     * ✨ 將註解重新附加到 Scenario
     */
    public String reattachComment(String scenarioContent, String scenarioName, String comment) {
        if (comment == null || comment.trim().isEmpty()) {
            return scenarioContent;
        }

        // 確保註解和 Scenario 之間只有一個空行
        String[] contentLines = scenarioContent.split("\\R");
        StringBuilder result = new StringBuilder();

        // 添加註解
        result.append(comment).append("\n");

        // 添加 Scenario 內容
        result.append(scenarioContent);

        return result.toString();
    }

    // ════════════════════════════════════════════════════════════════════════
    // 基本提取方法
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 提取 Feature 行
     */
    public String extractFeatureLine(String karateScript) {
        String[] lines = karateScript.split("\\R");
        for (String line : lines) {
            if (line.trim().startsWith("Feature:")) {
                return line.trim();
            }
        }
        return "Feature: Generated Test";
    }

    /**
     * 提取 Background
     */
    public String extractBackground(String karateScript) {
        StringBuilder background = new StringBuilder();
        String[] lines = karateScript.split("\\R");
        boolean inBackground = false;

        for (String line : lines) {
            String trimmed = line.trim();

            if (trimmed.startsWith("Background:")) {
                inBackground = true;
                continue;
            }

            if (inBackground) {
                if (trimmed.startsWith("Scenario") || trimmed.startsWith("@")) {
                    break;
                }
                background.append(line).append("\n");
            }
        }

        return background.toString().trim();
    }

    /**
     * 解析所有 Scenario（✨ 增強版：包含註解）
     */
    public List<Scenario> parseScenarios(String karateScript) {
        List<Scenario> scenarios = new ArrayList<>();
        String[] lines = karateScript.split("\\R");

        // ✨ 先提取所有註解
        Map<String, String> commentMap = extractComments(karateScript);

        int scenarioIndex = 0;
        int currentStart = -1;
        String currentName = null;
        List<String> currentLines = new ArrayList<>();

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();

            // 檢測 Scenario 開始
            if (trimmed.startsWith("Scenario:") || trimmed.startsWith("Scenario Outline:")) {
                // 保存上一個 Scenario
                if (currentStart != -1 && currentName != null) {
                    String content = String.join("\n", currentLines);
                    String comment = commentMap.getOrDefault(currentName, "");
                    scenarios.add(new Scenario(scenarioIndex++, currentName, currentStart, i - 1, content, comment));
                }

                // 開始新的 Scenario
                currentStart = i + 1;
                currentName = extractScenarioName(trimmed);
                currentLines = new ArrayList<>();
                currentLines.add(line);
            } else if (currentStart != -1 && !trimmed.startsWith("#")) {
                // ✨ 跳過註解行（註解已經單獨提取）
                currentLines.add(line);
            }
        }

        // 保存最後一個 Scenario
        if (currentStart != -1 && currentName != null) {
            String content = String.join("\n", currentLines);
            String comment = commentMap.getOrDefault(currentName, "");
            scenarios.add(new Scenario(scenarioIndex, currentName, currentStart, lines.length, content, comment));
        }

        System.out.println(String.format("   解析完成：%d 個 Scenarios", scenarios.size()));
        return scenarios;
    }

    /**
     * 提取 Scenario 名稱
     */
    private String extractScenarioName(String scenarioLine) {
        Pattern p = Pattern.compile("Scenario(?:\\s+Outline)?:\\s*(.+)");
        Matcher m = p.matcher(scenarioLine);
        return m.find() ? m.group(1).trim() : "Unknown";
    }

    // ════════════════════════════════════════════════════════════════════════
    // 分離方法（與偵測器整合）
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 根據 KarataSyntaxDetector 的問題分離 Scenarios
     */
    public SeparationResult separateByProblems(String karateScript,
                                               List<KarataSyntaxDetector.Problem> problems) {

        // 收集有問題的 Scenario 名稱
        Set<String> errorScenarioNames = new HashSet<>();
        for (KarataSyntaxDetector.Problem problem : problems) {
            errorScenarioNames.add(problem.scenarioName);
        }

        return separateByNames(karateScript, errorScenarioNames);
    }

    /**
     * 根據 SwaggerBasedValidator 的問題分離 Scenarios
     */
    public SeparationResult separateByIssues(String karateScript,
                                             List<SwaggerBasedValidator.ValidationIssue> issues) {

        // 收集有問題的 Scenario 名稱
        Set<String> errorScenarioNames = new HashSet<>();
        for (SwaggerBasedValidator.ValidationIssue issue : issues) {
            errorScenarioNames.add(issue.scenarioName);
        }

        return separateByNames(karateScript, errorScenarioNames);
    }

    /**
     * 核心分離邏輯
     */
    private SeparationResult separateByNames(String karateScript, Set<String> errorScenarioNames) {

        System.out.println("  分離正確和錯誤的 Scenarios...");

        String featureLine = extractFeatureLine(karateScript);
        String background = extractBackground(karateScript);
        List<Scenario> allScenarios = parseScenarios(karateScript);

        List<Scenario> correct = new ArrayList<>();
        List<Scenario> erroneous = new ArrayList<>();

        for (Scenario scenario : allScenarios) {
            if (errorScenarioNames.contains(scenario.getName())) {
                erroneous.add(scenario);
            } else {
                correct.add(scenario);
            }
        }

        System.out.println(String.format("     正確：%d 個 | 錯誤：%d 個",
                correct.size(), erroneous.size()));

        return new SeparationResult(featureLine, background, correct, erroneous);
    }

    // ════════════════════════════════════════════════════════════════════════
    // ✨ 增強的組裝方法
    // ════════════════════════════════════════════════════════════════════════

    /**
     * ✨ 組裝完整的 Karate 腳本（增強版：保留註解）
     */
    public String assemble(String featureLine, String background,
                           List<Scenario> correctScenarios,
                           List<Scenario> correctedScenarios) {

        System.out.println("  🔧 組裝完整腳本（保留註解）...");

        StringBuilder result = new StringBuilder();

        // 1. Feature 行
        result.append(featureLine).append("\n\n");

        // 2. Background
        if (background != null && !background.trim().isEmpty()) {
            result.append("Background:\n");
            for (String line : background.split("\\R")) {
                if (!line.trim().isEmpty()) {
                    result.append("    ").append(line.trim()).append("\n");
                }
            }
            result.append("\n");
        }

        // 3. 合併所有 Scenario（保持原始順序）
        List<Scenario> allScenarios = new ArrayList<>();
        allScenarios.addAll(correctScenarios);
        allScenarios.addAll(correctedScenarios);
        allScenarios.sort(Comparator.comparingInt(Scenario::getStartLine));

        // 4. 添加所有 Scenario（✨ 使用 getFullContent() 包含註解）
        for (int i = 0; i < allScenarios.size(); i++) {
            Scenario scenario = allScenarios.get(i);

            // ✨ 使用完整內容（包含註解）
            result.append(scenario.getFullContent());

            if (i < allScenarios.size() - 1) {
                result.append("\n\n");
            }
        }

        int totalComments = (int) allScenarios.stream()
                .filter(s -> s.getComments() != null && !s.getComments().trim().isEmpty())
                .count();

        System.out.println(String.format("     ✅ 已組裝 %d 個 Scenarios（保留 %d 個註解）",
                allScenarios.size(), totalComments));

        return result.toString();
    }

    /**
     * 簡化的組裝方法（使用 SeparationResult）
     */
    public String assemble(SeparationResult separation,
                           List<Scenario> correctedScenarios) {
        return assemble(
                separation.featureLine,
                separation.background,
                separation.correctScenarios,
                correctedScenarios
        );
    }
}