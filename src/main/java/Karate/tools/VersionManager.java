package Karate.tools;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.*;

/**
 * ════════════════════════════════════════════════════════════════════════════
 * 記憶體版本管理器（完全獨立，不依賴任何外部類別）
 * ════════════════════════════════════════════════════════════════════════════
 */
public class VersionManager {

    private Map<String, VersionInfo> versions;
    private String currentVersion;
    private String featureName;

    public static class VersionInfo {
        private final String version;
        private final String content;
        private final String reason;
        private final LocalDateTime timestamp;

        public VersionInfo(String version, String content, String reason) {
            this.version = version;
            this.content = content;
            this.reason = reason;
            this.timestamp = LocalDateTime.now();
        }

        public String getVersion() { return version; }
        public String getContent() { return content; }
        public String getReason() { return reason; }
        public LocalDateTime getTimestamp() { return timestamp; }
    }

    public VersionManager() {
        this.versions = new LinkedHashMap<>();
    }

    /**
     * 從內容中提取並設定 Feature 名稱
     */
    public void setFeatureNameFromContent(String content) {
        if (content != null && content.contains("Feature:")) {
            String[] lines = content.split("\\R");
            for (String line : lines) {
                if (line.trim().startsWith("Feature:")) {
                    this.featureName = line.substring(line.indexOf("Feature:") + 8).trim()
                            .replaceAll("[^a-zA-Z0-9\\s_-]", "")
                            .replaceAll("\\s+", "_");
                    if (this.featureName.length() > 50) {
                        this.featureName = this.featureName.substring(0, 50);
                    }
                    return;
                }
            }
        }
        this.featureName = "karate_test";
    }

    /**
     * 保存版本到記憶體
     */
    public void saveVersion(String version, String content, String reason) {
        if (featureName == null) setFeatureNameFromContent(content);
        versions.put(version, new VersionInfo(version, content, reason));
        currentVersion = version;

        System.out.println(String.format("  💾 已暫存版本 %s：%s（%,d 字元）",
                version, reason, content.length()));
    }

    /**
     * 取得當前版本內容
     */
    public String getCurrentContent() {
        return currentVersion != null ? versions.get(currentVersion).getContent() : null;
    }

    /**
     * 取得 Feature 名稱
     */
    public String getFeatureName() {
        return featureName;
    }

    /**
     * 列印版本歷史
     */
    public void printVersionHistory() {
        if (versions.isEmpty()) {
            System.out.println("\n📚 版本歷史：（無）");
            return;
        }
        System.out.println("\n📚 版本歷史：");
        for (VersionInfo info : versions.values()) {
            System.out.println(String.format("  %s - %s (%s, %,d 字元)",
                    info.getVersion(), info.getReason(),
                    info.getTimestamp().format(DateTimeFormatter.ofPattern("HH:mm:ss")),
                    info.getContent().length()));
        }
    }
}