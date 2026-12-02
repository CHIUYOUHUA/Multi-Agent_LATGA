package Karate.tools;

import java.util.ArrayList;
import java.util.List;

/**
 * 從簡單的 pattern 產生樣本，例如 ^P-\d{5}$ → P-12345、P-00000、P-99999。
 * 只處理「固定文字 + 字元類別 + 次數」的寫法；有 |、() 這些語法就回傳 null，由呼叫端退回格式樣本。
 */
final class PatternSamples {

    /** @param chars 這一格允許的字元（依序）；固定文字時是 null */
    private record Token(String chars, String literal, int count) {
        char low() { return chars.charAt(0); }
        char high() { return chars.charAt(chars.length() - 1); }

        String fill(char c) {
            return literal != null ? literal : String.valueOf(c).repeat(count);
        }

        String typical() {
            if (literal != null) return literal;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < count; i++) sb.append(chars.charAt((i + 1) % chars.length()));
            return sb.toString();
        }
    }

    private static final String DIGITS = "0123456789";
    private static final String LETTERS = "abcdefghijklmnopqrstuvwxyz";

    /** [a-z]、[12]、[A-Z0-9]、[0-9+\-] 這類字元類別展開成允許的字元；[^...] 這種排除寫法回傳 null。 */
    private static String expandClass(String cls) {
        if (cls.isEmpty() || cls.startsWith("^")) return null;
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < cls.length()) {
            char c = cls.charAt(i);
            if (c == '\\' && i + 1 < cls.length()) {
                char e = cls.charAt(i + 1);
                if (e == 'd') out.append(DIGITS);
                else if (e == 'w') out.append(LETTERS);
                else if (Character.isLetterOrDigit(e)) return null;
                else out.append(e);
                i += 2;
            } else if (i + 2 < cls.length() && cls.charAt(i + 1) == '-' && cls.charAt(i + 2) != '\\') {
                char to = cls.charAt(i + 2);
                if (to < c) return null;
                for (char x = c; x <= to; x++) out.append(x);
                i += 3;
            } else {
                out.append(c);
                i++;
            }
        }
        StringBuilder unique = new StringBuilder();
        out.chars().distinct().forEach(x -> unique.append((char) x));
        return unique.length() == 0 ? null : unique.toString();
    }

    final String typical, lowest, highest;
    /** 固定文字開頭時，拿掉開頭後的值；沒有固定開頭是 null */
    final String withoutPrefix;

    private final List<Token> tokens;

    private PatternSamples(List<Token> tokens) {
        this.tokens = tokens;
        StringBuilder t = new StringBuilder(), lo = new StringBuilder(), hi = new StringBuilder(), rest = new StringBuilder();
        for (int i = 0; i < tokens.size(); i++) {
            Token k = tokens.get(i);
            t.append(k.typical());
            lo.append(k.literal != null ? k.literal : k.fill(k.low()));
            hi.append(k.literal != null ? k.literal : k.fill(k.high()));
            if (i > 0) rest.append(k.typical());
        }
        typical = t.toString();
        lowest = lo.toString();
        highest = hi.toString();
        withoutPrefix = tokens.get(0).literal != null && tokens.size() > 1 ? rest.toString() : null;
    }

    /** 格式對、但和最大值差一個字元的值（通常是不存在的資源）：最後一個字元類別的最後一格，換成類別裡次大的字元。 */
    String nearHighest() {
        StringBuilder sb = new StringBuilder();
        int lastClass = -1;
        for (int i = 0; i < tokens.size(); i++) if (tokens.get(i).literal == null && tokens.get(i).chars.length() > 1) lastClass = i;
        for (int i = 0; i < tokens.size(); i++) {
            Token k = tokens.get(i);
            if (k.literal != null) { sb.append(k.literal); continue; }
            String part = k.fill(k.high());
            if (i == lastClass) part = part.substring(0, part.length() - 1) + k.chars.charAt(k.chars.length() - 2);
            sb.append(part);
        }
        return sb.toString();
    }

    static PatternSamples of(String pattern) {
        if (pattern == null) return null;
        String s = pattern.startsWith("^") ? pattern.substring(1) : pattern;
        if (s.endsWith("$")) s = s.substring(0, s.length() - 1);

        List<Token> tokens = new ArrayList<>();
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            String chars = null;
            String literal = null;
            if (c == '\\' && i + 1 < s.length()) {
                char e = s.charAt(i + 1);
                i += 2;
                if (e == 'd') chars = DIGITS;
                else if (e == 'w') chars = LETTERS;
                else if (Character.isLetterOrDigit(e)) return null;
                else literal = String.valueOf(e);
            } else if (c == '[') {
                int end = i + 1;
                while (end < s.length() && (s.charAt(end) != ']' || s.charAt(end - 1) == '\\')) end++;
                if (end >= s.length()) return null;
                chars = expandClass(s.substring(i + 1, end));
                if (chars == null) return null;
                i = end + 1;
            } else if ("|()*+?{}.^$]".indexOf(c) >= 0) {
                return null;
            } else {
                literal = String.valueOf(c);
                i++;
            }

            int count = 1;
            if (i < s.length() && "+*?{".indexOf(s.charAt(i)) >= 0) {
                char q = s.charAt(i);
                if (q == '{') {
                    int end = s.indexOf('}', i);
                    if (end < 0) return null;
                    String n = s.substring(i + 1, end).split(",")[0];
                    if (!n.matches("\\d+")) return null;
                    count = Integer.parseInt(n);
                    i = end + 1;
                } else {
                    count = q == '+' ? 1 : 0;
                    i++;
                }
            }
            if (count == 0) continue;
            int last = tokens.size() - 1;
            if (literal == null) {
                tokens.add(new Token(chars, null, count));
            } else if (last >= 0 && tokens.get(last).literal != null) {
                // 相鄰的固定文字併起來，「缺前綴」才會把 P- 整段拿掉
                tokens.set(last, new Token(null, tokens.get(last).literal + literal.repeat(count), 1));
            } else {
                tokens.add(new Token(null, literal.repeat(count), 1));
            }
        }
        return tokens.isEmpty() ? null : new PatternSamples(tokens);
    }
}
