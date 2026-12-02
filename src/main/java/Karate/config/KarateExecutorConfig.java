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
    /** DRY_RUN 等待上限（秒）。 */
    private int timeoutSeconds = 30;
    /** 一次 EXECUTE 驗證的總執行上限（秒）。 */
    private int executeTimeoutSeconds = 90;
    /** 單一 HTTP 連線上限（毫秒）。 */
    private int connectTimeoutMs = 5_000;
    /** 單一 HTTP 回應讀取上限（毫秒）。 */
    private int readTimeoutMs = 10_000;
    /** 兩個請求之間的間隔，用於避免公開 API 節流（毫秒）。 */
    private long requestDelayMs = 100;
    private boolean cleanupTempFiles = true;
    private boolean verboseOutput = false;
    private String reportDir = "target/karate-reports";

    // Getters and Setters

    public int getTimeoutSeconds() { return timeoutSeconds; }
    public void setTimeoutSeconds(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }

    public int getExecuteTimeoutSeconds() { return executeTimeoutSeconds; }
    public void setExecuteTimeoutSeconds(int executeTimeoutSeconds) {
        this.executeTimeoutSeconds = executeTimeoutSeconds;
    }

    public int getConnectTimeoutMs() { return connectTimeoutMs; }
    public void setConnectTimeoutMs(int connectTimeoutMs) { this.connectTimeoutMs = connectTimeoutMs; }

    public int getReadTimeoutMs() { return readTimeoutMs; }
    public void setReadTimeoutMs(int readTimeoutMs) { this.readTimeoutMs = readTimeoutMs; }

    public long getRequestDelayMs() { return requestDelayMs; }
    public void setRequestDelayMs(long requestDelayMs) { this.requestDelayMs = requestDelayMs; }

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
                .executeTimeoutSeconds(executeTimeoutSeconds)
                .connectTimeoutMs(connectTimeoutMs)
                .readTimeoutMs(readTimeoutMs)
                .requestDelayMs(requestDelayMs)
                .cleanupTempFiles(cleanupTempFiles)
                .verboseOutput(verboseOutput)
                .reportDir(reportDir);
    }

    @Override
    public String toString() {
        return String.format(
                "KarateExecutorConfig{timeoutSeconds=%d, executeTimeoutSeconds=%d, connectTimeoutMs=%d, readTimeoutMs=%d, requestDelayMs=%d, cleanupTempFiles=%s, verboseOutput=%s, reportDir='%s'}",
                timeoutSeconds, executeTimeoutSeconds, connectTimeoutMs, readTimeoutMs, requestDelayMs,
                cleanupTempFiles, verboseOutput, reportDir);
    }
}
