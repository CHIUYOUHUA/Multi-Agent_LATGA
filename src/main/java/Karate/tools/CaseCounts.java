package Karate.tools;

import java.util.ArrayList;
import java.util.List;

/**
 * 算一份 .feature 有幾個測試案例，和重要、中等、次要各幾個。
 * 一個 Scenario 是一個案例；Scenario Outline 的每一列 Examples 資料是一個案例。
 * 等級看 Examples 區塊（沒有就看 Scenario）上面的標籤，規則見 {@link CaseLevels}。
 */
public final class CaseCounts {

    private CaseCounts() {}

    /** knownIssue（已知問題）和 unconfirmed（基準列沒確認）是 important、medium、minor 裡面的一部分，不另外加進總數。 */
    public record Levels(int important, int medium, int minor, int unlabeled, int knownIssue, int unconfirmed) {
        public int total() {
            return important + medium + minor + unlabeled;
        }

        /** 「共 25 個（重要 8、中等 10、次要 7）」；沒分等的腳本只寫總數。 */
        public String describe() {
            if (important + medium + minor == 0) return "共 " + total() + " 個";
            StringBuilder s = new StringBuilder("共 " + total() + " 個（重要 " + important + "、中等 " + medium + "、次要 " + minor);
            if (unlabeled > 0) s.append("、沒分等 ").append(unlabeled);
            s.append("）");
            return s.toString();
        }
    }

    public static Levels levels(String feature) {
        int important = 0, medium = 0, minor = 0, unlabeled = 0, known = 0, unconfirmed = 0;
        List<String> pending = new ArrayList<>();   // 還沒用掉的標籤
        List<String> scenarioTags = List.of();
        List<String> rowTags = List.of();
        boolean outline = false, header = false;
        for (String line : feature.split("\n")) {
            String s = line.trim();
            if (s.isEmpty() || s.startsWith("#")) continue;
            if (s.startsWith("@")) { pending.add(s); continue; }
            List<String> rowLevel = null;
            if (s.startsWith("Scenario Outline:")) {
                outline = true; header = false;
                scenarioTags = List.copyOf(pending);
            } else if (s.startsWith("Scenario:")) {
                outline = false;
                rowLevel = List.copyOf(pending);
            } else if (outline && s.startsWith("Examples:")) {
                header = true;
                List<String> t = new ArrayList<>(scenarioTags);
                t.addAll(pending);
                rowTags = t;
            } else if (outline && s.startsWith("|")) {
                if (header) header = false; else rowLevel = rowTags;
            }
            pending.clear();
            if (rowLevel == null) continue;
            String tags = String.join(" ", rowLevel);
            if (has(tags, "@important")) important++;
            else if (has(tags, "@medium")) medium++;
            else if (has(tags, "@minor")) minor++;
            else unlabeled++;
            if (has(tags, "@known-issue")) known++;
            if (has(tags, "@unconfirmed")) unconfirmed++;
        }
        return new Levels(important, medium, minor, unlabeled, known, unconfirmed);
    }

    /** 放在 Feature 下面的說明（每行是註解）。 */
    public static String header(Levels l) {
        StringBuilder h = new StringBuilder("  # 案例數：").append(l.describe()).append('\n');
        if (l.knownIssue() > 0 || l.unconfirmed() > 0) {
            h.append("  #   其中");
            if (l.knownIssue() > 0) h.append("已知問題 ").append(l.knownIssue()).append(" 個");
            if (l.knownIssue() > 0 && l.unconfirmed() > 0) h.append("、");
            if (l.unconfirmed() > 0) h.append("基準列沒確認 ").append(l.unconfirmed()).append(" 個");
            h.append('\n');
        }
        return h.toString();
    }

    /** 把 header 插在 Feature: 那一行後面（空一行）；已經有「# 案例數：」就換掉。 */
    public static String withHeader(String feature, String header) {
        String[] lines = feature.split("\n", -1);
        StringBuilder out = new StringBuilder();
        boolean done = false;
        for (int i = 0; i < lines.length; i++) {
            String s = lines[i].trim();
            if (s.startsWith("# 案例數：") || (s.startsWith("#   ") && i > 0 && skipping(lines, i))) continue;
            out.append(lines[i]);
            if (i < lines.length - 1) out.append('\n');
            if (!done && s.startsWith("Feature:")) {
                out.append('\n').append(header);
                done = true;
            }
        }
        return done ? out.toString() : header + feature;
    }

    /** 第 i 行是不是舊的「# 案例數：」底下的細項。 */
    private static boolean skipping(String[] lines, int i) {
        for (int j = i - 1; j >= 0; j--) {
            String s = lines[j].trim();
            if (s.startsWith("# 案例數：")) return true;
            if (!s.startsWith("#   ")) return false;
        }
        return false;
    }

    private static boolean has(String tags, String tag) {
        for (String t : tags.split("\\s+")) if (t.equals(tag)) return true;
        return false;
    }
}
