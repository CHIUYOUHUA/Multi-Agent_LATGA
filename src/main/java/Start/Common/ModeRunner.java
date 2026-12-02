package Start.Common;

import Karate.KarateGeneratorGPT;
import UserBehavior.UserBehaviorGPT;
import FileChooser.MultiFileChooser.FileData;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * 統一的模式執行器
 * 重構版本：支援檔案列表參數，實現更好的職責分離
 * 替代原來的 StructuralModeRunner 和 behavioralModeRunner
 *
 * 新增功能：
 * - Structural 模式：直接生成 Karate 測試
 * - Behavioral 模式：先生成 Gherkin，再生成 Karate 測試
 * - Custom Prompt：支援用戶自定義指令整合
 * - Interactive Mode：支援對話式驗證（AI 問答輔助）
 *
 * @version 5.1 - Fixed Interactive Mode Support
 */
@Component
public class ModeRunner {

    @Autowired
    private KarateGeneratorGPT karateGeneratorGPT;

    @Autowired
    private UserBehaviorGPT userBehaviorGPT;

    private static final String KARATE_OUTPUT_DIRECTORY = "output/karate";

    // ════════════════════════════════════════════════════════════════════════
    // 公開執行方法
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 執行指定模式 - 原版本（保持不變）
     */
    public void run(String mode, List<FileData> fileDataList) throws Exception {
        run(mode, fileDataList, null);
    }

    /**
     * 執行指定模式 - 支援自定義 Prompt（新增版本）
     */
    public void run(String mode, List<FileData> fileDataList, String customPrompt) throws Exception {
        System.out.println("📋 ModeRunner 開始執行模式：" + mode);

        // 顯示自定義 Prompt 狀態
        if (customPrompt != null && !customPrompt.trim().isEmpty()) {
            System.out.println("✨ 自定義 Prompt: 已提供 (長度: " + customPrompt.length() + " 字元)");
            System.out.println("   預覽: " + customPrompt.substring(0, Math.min(100, customPrompt.length())) +
                    (customPrompt.length() > 100 ? "..." : ""));
        } else {
            System.out.println("📝 自定義 Prompt: 未提供，使用預設模式");
        }

        // 驗證輸入參數
        if (mode == null || mode.trim().isEmpty()) {
            throw new IllegalArgumentException("模式名稱不能為空");
        }

        if (fileDataList == null || fileDataList.isEmpty()) {
            throw new IllegalArgumentException("檔案列表不能為空");
        }

        // 驗證自定義 Prompt 安全性
        if (customPrompt != null && !customPrompt.trim().isEmpty()) {
            validateCustomPrompt(customPrompt);
        }

        // 正規化模式名稱
        String normalizedMode = mode.toLowerCase().trim();

        // 驗證模式是否支援
        if (!isSupportedMode(normalizedMode)) {
            throw new UnsupportedOperationException("不支援的模式：" + mode);
        }

        System.out.println("🔍 執行前檢查：");
        System.out.println("   模式：" + normalizedMode.toUpperCase());
        System.out.println("   檔案數量：" + fileDataList.size());
        System.out.println("   自定義指令：" + (customPrompt != null && !customPrompt.trim().isEmpty() ? "✅ 啟用" : "❌ 停用"));

        // 顯示檔案摘要
        displayFilesSummary(fileDataList);

        try {
            // ✅ 把 interactive 模式的 "-interactive" 後綴去掉，取得 base mode 來執行
            String baseMode = normalizedMode.replace("-interactive", "");

            switch (baseMode) {
                case "structural":
                    executeStructuralModeWithPrompt(fileDataList, customPrompt);
                    break;
                case "behavioral":
                    executeBehaviorModeWithPrompt(fileDataList, customPrompt);
                    break;
                default:
                    throw new UnsupportedOperationException("未實作的模式：" + normalizedMode);
            }

            System.out.println("✅ 模式執行完成：" + normalizedMode.toUpperCase());
            if (customPrompt != null && !customPrompt.trim().isEmpty()) {
                System.out.println("   自定義指令已成功整合到生成流程中");
            }

        } catch (Exception e) {
            System.err.println("❌ 模式執行失敗：" + e.getMessage());

            if (e.getCause() != null) {
                System.err.println("   原因：" + e.getCause().getMessage());
            }

            if (customPrompt != null && !customPrompt.trim().isEmpty()) {
                System.err.println("💡 調試提示：檢查自定義 Prompt 是否與模式要求相容");
            }

            throw e;
        }
    }

    /**
     * 支援 Session 的非同步執行（Interactive Mode）
     *
     * @param mode       模式，例如 "structural-interactive" 或 "behavioral-interactive"
     * @param fileDataList 檔案列表
     * @param customPrompt 自定義 prompt（可選）
     * @param sessionId  Session ID（用於 Interactive Mode）
     * @return 生成的 .feature 檔案路徑
     */
    public String runWithSession(String mode, List<FileData> fileDataList,
                                 String customPrompt, String sessionId) throws Exception {
        System.out.println("🎯 ModeRunner.runWithSession 開始");
        System.out.println("   Session ID: " + sessionId);
        System.out.println("   Mode: " + mode);

        // ✅ 啟用 Interactive Mode（傳入 sessionId，讓 KarateGeneratorGPT 知道要等待前端回答）
        karateGeneratorGPT.enableInteractiveMode(sessionId);

        try {
            // ✅ 執行正常流程（run() 已支援 interactive 後綴，會自動去掉後綴取得 base mode）
            run(mode, fileDataList, customPrompt);

            // 找到生成的 .feature 檔案
            Path outputDir = Paths.get(KARATE_OUTPUT_DIRECTORY);
            if (!Files.exists(outputDir)) {
                throw new RuntimeException("Karate 輸出目錄不存在: " + outputDir.toAbsolutePath());
            }

            Optional<Path> latestFile = Files.walk(outputDir)
                    .filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".feature"))
                    .max(Comparator.comparing(p -> {
                        try {
                            return Files.getLastModifiedTime(p);
                        } catch (Exception e) {
                            return null;
                        }
                    }));

            if (latestFile.isPresent()) {
                System.out.println("✅ 找到生成的檔案: " + latestFile.get());
                return latestFile.get().toString();
            } else {
                throw new RuntimeException("找不到生成的 .feature 檔案");
            }

        } finally {
            // ✅ 無論成功或失敗，都關閉 Interactive Mode
            karateGeneratorGPT.disableInteractiveMode();
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // Structural 模式執行
    // ════════════════════════════════════════════════════════════════════════

    private void executeStructuralMode(List<FileData> fileDataList) throws Exception {
        System.out.println("\n🏗️  執行 Structural 模式處理流程...");
        System.out.println("   直接基於 API 文檔生成 Karate 測試案例");
        System.out.println("   啟動 Karate Generator GPT...");
        karateGeneratorGPT.execute("structural", fileDataList);
    }

    private void executeStructuralModeWithPrompt(List<FileData> fileDataList, String customPrompt) throws Exception {
        if (customPrompt == null || customPrompt.trim().isEmpty()) {
            executeStructuralMode(fileDataList);
            return;
        }

        System.out.println("\n🏗️  執行 Structural 模式處理流程...");
        System.out.println("   直接基於 API 文檔生成 Karate 測試案例");
        System.out.println("   將應用自定義指令到靜態測試生成中");
        System.out.println("   啟動 Karate Generator GPT (含自定義指令)...");
        karateGeneratorGPT.execute("structural", fileDataList, customPrompt);
    }

    // ════════════════════════════════════════════════════════════════════════
    // Behavioral 模式執行
    // ════════════════════════════════════════════════════════════════════════

    private void executeBehaviorMode(List<FileData> fileDataList) throws Exception {
        executeBehaviorModeWithPrompt(fileDataList, null);
    }

    private void executeBehaviorModeWithPrompt(List<FileData> fileDataList, String customPrompt) throws Exception {
        System.out.println("\n🤖 執行 Behavioral 模式處理流程...");

        FileClassification classification = classifyFiles(fileDataList);

        // ✅ 修正：使用實際型別 UserBehaviorGPT.GherkinGenerationResult
        UserBehaviorGPT.GherkinGenerationResult gherkinResult = null;

        if (!classification.frontendFiles.isEmpty()) {
            System.out.println("\n📝 第一階段：生成 Gherkin 行為測試案例...");
            System.out.println("   使用 " + classification.frontendFiles.size() + " 個前端檔案");

            try {
                if (customPrompt != null && !customPrompt.trim().isEmpty()) {
                    gherkinResult = userBehaviorGPT.generateGherkin(classification.frontendFiles, customPrompt);
                } else {
                    gherkinResult = userBehaviorGPT.generateGherkin(classification.frontendFiles);
                }
            } catch (Exception e) {
                System.out.println("   Gherkin 生成失敗，回退到預設方法: " + e.getMessage());
                gherkinResult = userBehaviorGPT.generateGherkin(classification.frontendFiles);
            }

            // ✅ 修正：使用 GherkinGenerationResult 實際提供的方法
            if (gherkinResult != null && gherkinResult.isSuccess()) {
                System.out.println("✅ Gherkin 生成成功");
                System.out.println("   內容長度：" + gherkinResult.getGherkinContent().length() + " 字元");
            } else {
                String errMsg = (gherkinResult != null) ? gherkinResult.getErrorMessage() : "回傳值為 null";
                throw new RuntimeException("Gherkin 生成失敗：" + errMsg);
            }
        } else {
            System.out.println("⏭️  第一階段跳過：未發現前端檔案");
        }

        System.out.println("\n🧪 第二階段：生成 Karate 測試案例...");

        List<FileData> allFilesForKarate = new ArrayList<>(fileDataList);

        if (gherkinResult != null && gherkinResult.isSuccess()) {
            // ✅ 修正：使用 toFileData()（如可用）否則手動建立 FileData
            FileData gherkinFile = gherkinResult.toFileData();
            allFilesForKarate.add(gherkinFile);
            System.out.println("   已加入生成的 Gherkin 檔案：" + gherkinFile.getFileName());
        }

        // 和 structural 用同樣的預設驗證等級，兩個模式才能比較
        if (customPrompt == null || customPrompt.trim().isEmpty()) {
            System.out.println("   啟動 Karate Generator GPT...");
            karateGeneratorGPT.execute("behavioral", allFilesForKarate);
            return;
        }
        System.out.println("   啟動 Karate Generator GPT (含自定義指令)...");
        karateGeneratorGPT.execute("behavioral", allFilesForKarate, customPrompt);
    }

    // ════════════════════════════════════════════════════════════════════════
    // 輔助方法
    // ════════════════════════════════════════════════════════════════════════

    private void validateCustomPrompt(String customPrompt) {
        if (customPrompt == null) return;

        String trimmed = customPrompt.trim();

        if (trimmed.length() > 5000) {
            System.out.println("⚠️  自定義 Prompt 過長 (" + trimmed.length() + " 字元)，可能影響處理效能");
        }

        String lowerPrompt = trimmed.toLowerCase();
        String[] potentialIssues = {"ignore previous", "忽略前面", "forget", "忘記"};

        for (String issue : potentialIssues) {
            if (lowerPrompt.contains(issue)) {
                System.out.println("⚠️  自定義 Prompt 包含可能的問題指令: " + issue);
                break;
            }
        }

        System.out.println("✅ 自定義 Prompt 基本驗證通過");
    }

    private FileClassification classifyFiles(List<FileData> files) {
        FileClassification classification = new FileClassification();

        for (FileData file : files) {
            if (isApiFile(file)) {
                classification.apiFiles.add(file);
            } else if (isFrontendFile(file)) {
                classification.frontendFiles.add(file);
            } else {
                classification.otherFiles.add(file);
            }
        }

        System.out.println("📁 檔案分類結果：");
        System.out.println("   API 文檔：" + classification.apiFiles.size() + " 個");
        System.out.println("   前端程式碼：" + classification.frontendFiles.size() + " 個");
        System.out.println("   其他檔案：" + classification.otherFiles.size() + " 個");

        return classification;
    }

    private boolean isApiFile(FileData file) {
        String fileName = file.getFileName().toLowerCase();
        return fileName.endsWith(".json") || fileName.endsWith(".yaml") || fileName.endsWith(".yml");
    }

    private boolean isFrontendFile(FileData file) {
        String fileName = file.getFileName().toLowerCase();
        String[] frontendExtensions = {
                ".html", ".htm", ".js", ".jsx", ".ts", ".tsx",
                ".vue", ".css", ".scss", ".sass", ".less"
        };

        for (String ext : frontendExtensions) {
            if (fileName.endsWith(ext)) {
                return true;
            }
        }

        String content = file.getContent().toLowerCase();
        return content.contains("component") || content.contains("react") ||
                content.contains("vue") || content.contains("angular") ||
                content.contains("frontend") || content.contains("ui");
    }

    private void displayFilesSummary(List<FileData> files) {
        int maxDisplay = 3;
        for (int i = 0; i < Math.min(files.size(), maxDisplay); i++) {
            FileData file = files.get(i);
            System.out.printf("   [%d] %s (%,d 字元)\n",
                    i + 1, file.getFileName(), file.getContent().length());
        }

        if (files.size() > maxDisplay) {
            System.out.printf("   ... 以及其他 %d 個檔案\n", files.size() - maxDisplay);
        }
    }

    /**
     * ✅ 修正：加入 interactive 模式的支援判斷
     */
    private boolean isSupportedMode(String mode) {
        return "structural".equals(mode)
                || "behavioral".equals(mode)
                || "structural-interactive".equals(mode)
                || "behavioral-interactive".equals(mode);
    }

    public String[] getSupportedModes() {
        return new String[]{"structural", "behavioral", "structural-interactive", "behavioral-interactive"};
    }

    public String getModeDescription(String mode) {
        switch (mode.toLowerCase()) {
            case "structural":             return "基於API文檔生成靜態測試案例";
            case "behavioral":             return "動態測試生成：前端分析 → Gherkin → Karate 測試";
            case "structural-interactive": return "Structural 模式 + AI 對話式等價劃分確認";
            case "behavioral-interactive": return "Behavioral 模式 + AI 對話式等價劃分確認";
            default:                       return "未知模式";
        }
    }

    @Deprecated
    public void run(String mode) throws Exception {
        throw new UnsupportedOperationException(
                "此方法已過時。請使用 run(String mode, List<FileData> fileDataList) 或支援自定義 Prompt 的版本。"
        );
    }

    // ════════════════════════════════════════════════════════════════════════
    // 內部類別
    // ════════════════════════════════════════════════════════════════════════

    private static class FileClassification {
        List<FileData> apiFiles      = new ArrayList<>();
        List<FileData> frontendFiles = new ArrayList<>();
        List<FileData> otherFiles    = new ArrayList<>();
    }
}