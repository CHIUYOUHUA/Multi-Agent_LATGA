package Karate.config;

import Karate.tools.KarateExecutor;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Karate執行器配置類 v5.0
 * 對應 KarateExecutor v5.0（Runner API 模式，移除 subprocess 相關設定）
 */
@ConfigurationProperties(prefix = "karate.executor")
public class KarateExecutorConfig {

    // v5.0 移除：jarPath, javaCommand, executionMode（全部改用 Runner API）
    private int timeoutSeconds = 600;
    private boolean cleanupTempFiles = true;
    private boolean verboseOutput = false;
    private String reportDir = "target/karate-reports";

    // Getters and Setters

    public int getTimeoutSeconds() { return timeoutSeconds; }
    public void setTimeoutSeconds(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }

    public boolean isCleanupTempFiles() { return cleanupTempFiles; }
    public void setCleanupTempFiles(boolean cleanupTempFiles) { this.cleanupTempFiles = cleanupTempFiles; }

    public boolean isVerboseOutput() { return verboseOutput; }
    public void setVerboseOutput(boolean verboseOutput) { this.verboseOutput = verboseOutput; }

    public String getReportDir() { return reportDir; }
    public void setReportDir(String reportDir) { this.reportDir = reportDir; }

    /**
     * 轉換為 KarateExecutor.ExecutorConfig（v5.0）
     */
    public KarateExecutor.ExecutorConfig toExecutorConfig() {
        return KarateExecutor.ExecutorConfig.defaultConfig()
                .timeoutSeconds(timeoutSeconds)
                .cleanupTempFiles(cleanupTempFiles)
                .verboseOutput(verboseOutput)
                .reportDir(reportDir);
    }

    @Override
    public String toString() {
        return String.format(
                "KarateExecutorConfig{timeoutSeconds=%d, cleanupTempFiles=%s, verboseOutput=%s, reportDir='%s'}",
                timeoutSeconds, cleanupTempFiles, verboseOutput, reportDir);
    }
}