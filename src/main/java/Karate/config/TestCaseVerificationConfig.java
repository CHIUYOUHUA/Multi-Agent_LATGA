package Karate.config;

import Karate.tools.TestCaseVerification;
import Karate.tools.KarateExecutor;
import Karate.config.KarateExecutorConfig;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * TestCaseVerification Spring Boot 配置類 v5.0
 * 對應 KarateExecutor v5.0（Runner API 模式）
 *
 * v5.0 移除：javaCommand, karateJarPath, executionMode, ExecutionMode.AUTO_DETECT
 * v5.0 新增：reportDir
 */
@Configuration
@EnableConfigurationProperties({
        TestCaseVerificationConfig.KarateExecutorProperties.class,
        TestCaseVerificationConfig.QualityAssuranceProperties.class
})
public class TestCaseVerificationConfig {

    /**
     * Karate 執行器配置屬性（v5.0）
     * 移除所有 subprocess 相關設定，改用 Runner API
     */
    @ConfigurationProperties(prefix = "karate.verification.executor")
    public static class KarateExecutorProperties {
        private int timeoutSeconds = 600;
        private boolean cleanupTempFiles = true;
        private boolean verboseOutput = false;
        private String reportDir = "target/karate-reports";

        public int getTimeoutSeconds()             { return timeoutSeconds; }
        public void setTimeoutSeconds(int v)        { this.timeoutSeconds = v; }

        public boolean isCleanupTempFiles()         { return cleanupTempFiles; }
        public void setCleanupTempFiles(boolean v)  { this.cleanupTempFiles = v; }

        public boolean isVerboseOutput()            { return verboseOutput; }
        public void setVerboseOutput(boolean v)     { this.verboseOutput = v; }

        public String getReportDir()                { return reportDir; }
        public void setReportDir(String v)          { this.reportDir = v; }

        /**
         * 轉換為 KarateExecutor.ExecutorConfig（v5.0）
         */
        public KarateExecutor.ExecutorConfig toExecutorConfig() {
            return KarateExecutor.ExecutorConfig.defaultConfig()
                    .timeoutSeconds(this.timeoutSeconds)
                    .cleanupTempFiles(this.cleanupTempFiles)
                    .verboseOutput(this.verboseOutput);
        }
    }

    /**
     * 質量保證配置屬性（不變）
     */
    @ConfigurationProperties(prefix = "karate.verification.quality-assurance")
    public static class QualityAssuranceProperties {
        private int maxIterations = 3;
        private boolean enableExecutionValidation = true;
        private boolean enableCustomPrompt = true;

        public int getMaxIterations()                        { return maxIterations; }
        public void setMaxIterations(int v)                  { this.maxIterations = v; }

        public boolean isEnableExecutionValidation()         { return enableExecutionValidation; }
        public void setEnableExecutionValidation(boolean v)  { this.enableExecutionValidation = v; }

        public boolean isEnableCustomPrompt()                { return enableCustomPrompt; }
        public void setEnableCustomPrompt(boolean v)         { this.enableCustomPrompt = v; }
    }

    /**
     * 主要的 TestCaseVerification Bean
     */
    @Bean
    public TestCaseVerification testCaseVerification(
            ChatModel chatModel,
            KarateExecutorProperties executorProperties) {

        KarateExecutor.ExecutorConfig executorConfig = executorProperties.toExecutorConfig();

        System.out.println("   初始化 TestCaseVerification:");
        System.out.println("   超時設定: " + executorProperties.getTimeoutSeconds() + " 秒");
        System.out.println("   Report 目錄: " + executorProperties.getReportDir());
        System.out.println("   詳細輸出: " + executorProperties.isVerboseOutput());
        System.out.println("   執行模式: Runner API（同 JVM 直接執行，真實 HTTP 請求）");

        return new TestCaseVerification(chatModel, executorConfig);
    }

    /**
     * 向後兼容：舊版 KarateExecutorConfig 轉換
     */
    @Bean("legacyExecutorConfigConverter")
    public KarateExecutor.ExecutorConfig legacyExecutorConfigConverter(
            @Autowired(required = false) KarateExecutorConfig legacyConfig) {

        if (legacyConfig != null) {
            System.out.println(" 檢測到舊版 KarateExecutorConfig，正在轉換...");
            return legacyConfig.toExecutorConfig();
        } else {
            System.out.println(" 使用新版配置系統");
            return KarateExecutor.ExecutorConfig.defaultConfig();
        }
    }

    /**
     * 開發環境配置
     */
    @Bean("developmentExecutorConfig")
    @Profile("development")
    public KarateExecutor.ExecutorConfig developmentExecutorConfig() {
        return KarateExecutor.ExecutorConfig.defaultConfig()
                .timeoutSeconds(60)
                .verboseOutput(true)
                .cleanupTempFiles(false);  // 保留臨時檔案以便調試
    }

    /**
     * 生產環境配置
     */
    @Bean("productionExecutorConfig")
    @Profile("production")
    public KarateExecutor.ExecutorConfig productionExecutorConfig() {
        return KarateExecutor.ExecutorConfig.defaultConfig()
                .timeoutSeconds(600)
                .verboseOutput(false)
                .cleanupTempFiles(true);
    }

    /**
     * 測試環境配置
     */
    @Bean("testingExecutorConfig")
    @Profile("test")
    public KarateExecutor.ExecutorConfig testingExecutorConfig() {
        return KarateExecutor.ExecutorConfig.quickCheck()
                .verboseOutput(true)
                .cleanupTempFiles(true);
    }

    /**
     * 啟動時顯示配置資訊
     */
    @Bean
    public String displayConfigurationInfo(
            KarateExecutorProperties executorProperties,
            QualityAssuranceProperties qaProperties) {

        StringBuilder info = new StringBuilder();
        info.append("\n").append("=".repeat(60)).append("\n");
        info.append(" TestCaseVerification 配置資訊 (v5.0 Runner API)\n");
        info.append("=".repeat(60)).append("\n");

        info.append(" 執行器配置:\n");
        info.append("   超時時間: ").append(executorProperties.getTimeoutSeconds()).append(" 秒\n");
        info.append("   清理臨時檔案: ").append(executorProperties.isCleanupTempFiles() ? "是" : "否").append("\n");
        info.append("   詳細輸出: ").append(executorProperties.isVerboseOutput() ? "是" : "否").append("\n");
        info.append("   Report 目錄: ").append(executorProperties.getReportDir()).append("\n");
        info.append("   執行模式: Runner API（移除 subprocess，直接發送 HTTP 請求）\n");

        info.append("\n 質量保證配置:\n");
        info.append("   最大迭代次數: ").append(qaProperties.getMaxIterations()).append("\n");
        info.append("   啟用執行驗證: ").append(qaProperties.isEnableExecutionValidation() ? "是" : "否").append("\n");
        info.append("   支援自定義 Prompt: ").append(qaProperties.isEnableCustomPrompt() ? "是" : "否").append("\n");

        info.append("\n 環境檢查:\n");
        info.append("   Karate Runner API 已就緒\n");
        info.append("   執行方式: 同 JVM 直接執行\n");
        info.append("=".repeat(60)).append("\n");

        System.out.println(info.toString());
        return "TestCaseVerification 配置已載入";
    }
}