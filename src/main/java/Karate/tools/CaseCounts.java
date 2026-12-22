package Karate.tools;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

    /** 一個端點（「GET /api/students」）的案例數。 */
    public record Operation(String key, Levels levels) {}

    /** 對不到 Swagger 端點的案例放在這個名稱下面，各端點加起來才會等於總數。 */
    public static final String OTHER = "其他（對不到 Swagger 的端點）";

    /**
     * 每個端點各有幾個案例，順序和 Swagger 一樣；沒有案例的端點也列出來（0 個）。
     * 一個 Scenario 有好幾個請求時（先建立再刪除），算在最後一個請求的端點，和 {@link CaseLevels} 一樣。
     */
    public static List<Operation> byOperation(String feature, SwaggerSpec spec) {
        Map<String, StringBuilder> blocks = new LinkedHashMap<>();
        for (String key : spec.endpointKeys()) blocks.put(key, new StringBuilder());
        for (String block : scenarios(feature)) {
            List<ScriptCalls.Call> calls = ScriptCalls.parse(block);
            ScriptCalls.Call last = calls.isEmpty() ? null : calls.get(calls.size() - 1);
            SwaggerSpec.Endpoint ep = last == null ? null : spec.matchEndpoint(last.method(), last.path());
            blocks.computeIfAbsent(ep == null ? OTHER : ep.key, k -> new StringBuilder()).append(block).append('\n');
        }
        List<Operation> out = new ArrayList<>();
        blocks.forEach((key, text) -> out.add(new Operation(key, levels(text.toString()))));
        return out;
    }

    /** 每個 Scenario 一段，包含它前面的標籤；Background 不算。 */
    private static List<String> scenarios(String feature) {
        String[] lines = feature.split("\n");
        List<Integer> starts = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            String s = lines[i].trim();
            if (!s.startsWith("Scenario:") && !s.startsWith("Scenario Outline:")) continue;
            int start = i;
            while (start > 0 && lines[start - 1].trim().matches("|[#@].*")) start--;
            starts.add(start);
        }
        List<String> out = new ArrayList<>();
        for (int k = 0; k < starts.size(); k++) {
            int end = k + 1 < starts.size() ? starts.get(k + 1) : lines.length;
            out.add(String.join("\n", List.of(lines).subList(starts.get(k), end)));
        }
        return out;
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

    /** 同上，再加上每個端點各幾個。 */
    public static String header(Levels l, List<Operation> operations) {
        StringBuilder h = new StringBuilder(header(l));
        for (Operation o : operations) h.append("  #   ").append(o.key()).append("：").append(o.levels().describe()).append('\n');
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
