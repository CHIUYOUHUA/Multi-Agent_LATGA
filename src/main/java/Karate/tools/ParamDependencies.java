package Karate.tools;

import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 同一個請求裡兩個參數的大小關係（Martin-Lopez 2019 分類的 Relational / Arithmetic 依賴），例如
 * minCredits ≤ maxCredits、startDate &lt; endDate。
 *
 * 找法（每一步的論文依據寫在 docs/精簡方法F新版.md）：
 *   ① 說明文字：欄位、物件、操作的說明裡提到同一層的另一個欄位（Grent, Akimov &amp; Aniche 2021），
 *      再用句型表判斷方向和能不能相等（RestCT, Wu et al. 2022 的句型樣式）
 *   ② 命名規則：同一層、型別可以比較，名稱只差在 start/end、min/max、from/to、begin/finish（LATGA 自己的啟發式，
 *      Martin-Lopez 2019 說大小關係常常只隱含在參數的意思裡）
 *   ③ Agent：可開關，由外部傳進來（RESTGPT, Kim et al. 2024）
 * 找到的依賴都要用真實請求確認（ParamHttpVerifier：A=B、A 比 B 大一格兩列）。
 */
public final class ParamDependencies {

    private ParamDependencies() {}

    public enum Source {
        /** ① 規格的說明文字有寫 */
        DESCRIPTION,
        /** ② 只靠名稱推測 */
        NAMING,
        /** ③ Agent 提出 */
        AGENT
    }

    /**
     * low ≤ high（strict 時 low &lt; high）。
     * @param strict true：不能相等；false：可以相等；null：說明沒寫或比不到句型，不知道能不能相等
     * @param evidence 說明原文或命名規則，寫進報告
     */
    public record Dependency(String endpointKey, String low, String high, Boolean strict, Source source, String evidence) {
        public String text() {
            return low + (Boolean.TRUE.equals(strict) ? " < " : Boolean.FALSE.equals(strict) ? " <= " : " <=? ") + high;
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 句型表：主詞（S）和受詞（O）的關係。中英文都要，Swagger 可以用任何語言寫
    // ════════════════════════════════════════════════════════════════════════

    private enum Rel { LE, LT, GE, GT }

    private record Phrase(String text, Rel rel) {}

    private static final List<Phrase> PHRASES = new ArrayList<>();

    private static void phrases(Rel rel, String... texts) {
        for (String t : texts) PHRASES.add(new Phrase(t.toLowerCase(), rel));
    }

    static {
        phrases(Rel.LE, "不能大於", "不得大於", "不可大於", "不應大於", "不大於", "不能超過", "不得超過", "不可超過", "不超過",
                "小於或等於", "小於等於", "不能晚於", "不得晚於", "不可晚於", "不晚於", "至多",
                "at most", "no more than", "not more than", "not greater than", "no greater than", "must not exceed",
                "cannot exceed", "can not exceed", "not exceed", "less than or equal", "no later than", "not later than",
                "not after", "<=", "≤");
        phrases(Rel.GE, "不能小於", "不得小於", "不可小於", "不應小於", "不小於", "不能少於", "不得少於", "不少於",
                "大於或等於", "大於等於", "不能早於", "不得早於", "不可早於", "不早於", "至少",
                "at least", "no less than", "not less than", "no fewer than", "not fewer than", "greater than or equal",
                "no earlier than", "not earlier than", "not before", ">=", "≥");
        phrases(Rel.LT, "必須小於", "應小於", "小於", "少於", "必須早於", "早於",
                "less than", "fewer than", "smaller than", "earlier than", "before", "<");
        phrases(Rel.GT, "必須大於", "應大於", "大於", "多於", "必須晚於", "晚於",
                "greater than", "more than", "larger than", "later than", "after", ">");
        // 長的先比：「不能大於」要先於「大於」、「less than or equal」要先於「less than」
        PHRASES.sort(Comparator.comparingInt((Phrase p) -> p.text.length()).reversed());
    }

    /** ② 成對的字：前面的是小的一邊 */
    private static final String[][] PAIRS = {
            {"start", "end"}, {"min", "max"}, {"minimum", "maximum"}, {"from", "to"}, {"begin", "finish"}};

    // ════════════════════════════════════════════════════════════════════════
    // 入口
    // ════════════════════════════════════════════════════════════════════════

    /** ① 和 ② 找到的依賴；同一對欄位兩種都找到時用 ①（有寫能不能相等）。 */
    public static List<Dependency> find(SwaggerSpec spec) {
        List<Dependency> out = new ArrayList<>();
        for (SwaggerSpec.Endpoint ep : spec.endpoints()) out.addAll(find(ep));
        return out;
    }

    public static List<Dependency> find(SwaggerSpec.Endpoint ep) {
        Map<String, Dependency> byPair = new LinkedHashMap<>();
        for (Dependency d : fromDescriptions(ep)) byPair.putIfAbsent(pairKey(d), d);
        for (Dependency d : fromNames(ep)) byPair.putIfAbsent(pairKey(d), d);
        return new ArrayList<>(byPair.values());
    }

    /**
     * ③ Agent 提出的依賴：只收 "a &lt;= b"、"a &lt; b"、"a &gt;= b"、"a &gt; b" 這種寫法（IDL 的 Relational 語法），
     * 而且兩個欄位都存在、同一層、型別可以比較。已經有 ① 或 ② 的同一對欄位不重複。
     * @return 收下的依賴；不合格的寫進 rejected
     */
    public static List<Dependency> fromAgent(SwaggerSpec.Endpoint ep, List<String> proposals, List<Dependency> known, List<String> rejected) {
        List<Dependency> out = new ArrayList<>();
        Pattern rule = Pattern.compile("^\\s*([\\w.\\[\\]]+)\\s*(<=|>=|<|>)\\s*([\\w.\\[\\]]+)\\s*$");
        for (String raw : proposals) {
            Matcher m = rule.matcher(raw == null ? "" : raw);
            if (!m.matches()) {
                rejected.add(ep.key + " " + raw + "：不是 a <= b 這種大小關係");
                continue;
            }
            ParamConstraint a = ep.param(m.group(1)), b = ep.param(m.group(3));
            if (a == null || b == null || a == b) {
                rejected.add(ep.key + " " + raw + "：欄位不存在");
                continue;
            }
            if (!sameLevel(a, b) || !comparable(a, b)) {
                rejected.add(ep.key + " " + raw + "：不在同一層或型別不能比較");
                continue;
            }
            String op = m.group(2);
            boolean lowFirst = op.startsWith("<");
            Dependency d = new Dependency(ep.key, lowFirst ? a.name : b.name, lowFirst ? b.name : a.name,
                    op.length() == 1, Source.AGENT, raw.trim());
            if (known.stream().anyMatch(k -> pairKey(k).equals(pairKey(d))) || out.stream().anyMatch(k -> pairKey(k).equals(pairKey(d)))) continue;
            out.add(d);
        }
        return out;
    }

    // ════════════════════════════════════════════════════════════════════════
    // ① 說明文字
    // ════════════════════════════════════════════════════════════════════════

    private static List<Dependency> fromDescriptions(SwaggerSpec.Endpoint ep) {
        List<Dependency> out = new ArrayList<>();
        List<ParamConstraint> params = candidates(ep);
        // 欄位自己的說明：主詞是這個欄位（「最少學分，不能大於 maxCredits」）
        for (ParamConstraint owner : params) {
            for (String sentence : sentences(owner.description)) {
                List<Mention> mentions = mentions(sentence, params, owner);
                // 不同層有同名欄位時（startDate 和 schedule[].startDate），先用和自己同一層的
                Mention other = mentions.stream().filter(x -> x.param != owner && sameLevel(x.param, owner)).findFirst()
                        .orElse(mentions.stream().filter(x -> x.param != owner).findFirst().orElse(null));
                if (other == null) continue;
                Mention ownerMention = mentions.stream().filter(x -> x.param == owner).findFirst().orElse(null);
                // 說明裡自己的名字寫在後面：主詞是先出現的那個
                ParamConstraint subject = ownerMention != null && ownerMention.start > other.start ? other.param : owner;
                ParamConstraint object = subject == owner ? other.param : owner;
                // 句型從主詞後面找；主詞沒寫出來（欄位說明自己）就從句子開頭找
                int from = subject == owner ? (ownerMention == null ? 0 : ownerMention.end) : other.end;
                add(out, ep, subject, object, sentence, from);
            }
        }
        // 物件和操作的說明：先出現的是主詞（「endDate 必須晚於 startDate」）
        for (Map.Entry<String, String> scope : ep.descriptions.entrySet()) {
            for (String sentence : sentences(scope.getValue())) {
                List<Mention> mentions = mentions(sentence, params, null);
                if (SwaggerSpec.Endpoint.OPERATION_SCOPE.equals(scope.getKey()) == false)
                    mentions.removeIf(x -> !prefix(x.param).equals(scope.getKey()));
                if (mentions.size() < 2) continue;
                // 主詞是最先出現的名稱；同一個位置可能對到不同層的同名欄位，取第一個有同層對象的
                int first = mentions.get(0).start;
                for (Mention s : mentions) {
                    if (s.start != first) break;
                    Mention o = mentions.stream().filter(x -> x.start > s.start && x.param != s.param && sameLevel(x.param, s.param)).findFirst().orElse(null);
                    if (o == null) continue;
                    add(out, ep, s.param, o.param, sentence, s.end);
                    break;
                }
            }
        }
        return out;
    }

    private static void add(List<Dependency> out, SwaggerSpec.Endpoint ep, ParamConstraint subject, ParamConstraint object,
                            String sentence, int from) {
        if (!sameLevel(subject, object) || !comparable(subject, object)) return;
        Rel rel = relation(sentence, from);
        if (rel == null) {
            // 提到另一個欄位但比不到句型：方向用命名規則，不行就不收
            String[] byName = namedPair(subject, object);
            if (byName != null) out.add(new Dependency(ep.key, byName[0], byName[1], null, Source.DESCRIPTION, sentence.trim()));
            return;
        }
        boolean subjectIsLow = rel == Rel.LE || rel == Rel.LT;
        out.add(new Dependency(ep.key, subjectIsLow ? subject.name : object.name, subjectIsLow ? object.name : subject.name,
                rel == Rel.LT || rel == Rel.GT, Source.DESCRIPTION, sentence.trim()));
    }

    /** 主詞之後的第一個句型；找不到再從句子開頭找。 */
    private static Rel relation(String sentence, int from) {
        String lower = sentence.toLowerCase();
        Rel r = firstPhrase(lower.substring(Math.min(from, lower.length())));
        return r != null ? r : firstPhrase(lower);
    }

    private static Rel firstPhrase(String text) {
        int best = Integer.MAX_VALUE;
        Rel rel = null;
        for (Phrase p : PHRASES) {
            int i = indexOfPhrase(text, p.text);
            // 同一個位置以長的為準（PHRASES 已經依長度排序）
            if (i >= 0 && i < best) {
                best = i;
                rel = p.rel;
            }
        }
        // 句型表沒有的否定寫法：「must not be less than」「不應該小於」，前面緊接著否定詞就反過來。
        // 否定詞和句型之間只能是助動詞（be、should、應該、能…），「不可空白，且必須晚於」的「不」屬於別的子句，不算
        if (rel != null && negatedRightBefore(text.substring(Math.max(0, best - NEGATION_WINDOW), best))) rel = negate(rel);
        return rel;
    }

    private static boolean negatedRightBefore(String window) {
        Matcher m = NEGATION.matcher(window);
        int end = -1;
        while (m.find()) end = m.end();
        return end >= 0 && NEGATION_GAP.matcher(window.substring(end)).matches();
    }

    private static final Pattern NEGATION = Pattern.compile("(?<![a-z])(not|never|cannot)(?![a-z])|n't|不|勿|禁止");
    /** 否定詞和句型之間允許的字：空白和助動詞 */
    private static final Pattern NEGATION_GAP = Pattern.compile(
            "\\s*(?:(?:be|is|are|should|must|shall|can|will|能|得|可|應該|應|會|要|該|准|許)\\s*)*");
    /** 否定詞和句型之間最多隔幾個字（must not be less than） */
    private static final int NEGATION_WINDOW = 12;

    private static Rel negate(Rel r) {
        return switch (r) {
            case LT -> Rel.GE;
            case GT -> Rel.LE;
            case LE -> Rel.GT;
            case GE -> Rel.LT;
        };
    }

    /** 英文句型要整字比對（before 不能比到 beforehand）；中文和符號直接找。 */
    private static int indexOfPhrase(String text, String phrase) {
        if (!phrase.matches("[a-z ]+")) return text.indexOf(phrase);
        Matcher m = Pattern.compile("(?<![a-z])" + Pattern.quote(phrase) + "(?![a-z])").matcher(text);
        return m.find() ? m.start() : -1;
    }

    private record Mention(ParamConstraint param, int start, int end) {}

    /** 句子裡提到的欄位（整字比對，同一個位置取最長的名稱），依出現的位置排序。 */
    private static List<Mention> mentions(String sentence, List<ParamConstraint> params, ParamConstraint owner) {
        List<Mention> found = new ArrayList<>();
        for (ParamConstraint p : params) {
            String name = lastName(p);
            if (name.length() < 2) continue;
            Matcher m = Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(name) + "(?![A-Za-z0-9_])").matcher(sentence);
            if (m.find()) found.add(new Mention(p, m.start(), m.end()));
        }
        found.removeIf(a -> found.stream().anyMatch(b -> b != a && b.start <= a.start && b.end >= a.end && (b.end - b.start) > (a.end - a.start)));
        found.sort(Comparator.comparingInt(Mention::start));
        return found;
    }

    private static List<String> sentences(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isBlank()) return out;
        for (String s : text.split("[。；;！？!?\\n]|\\.(?=\\s|$)")) if (!s.isBlank()) out.add(s);
        return out;
    }

    // ════════════════════════════════════════════════════════════════════════
    // ② 命名規則
    // ════════════════════════════════════════════════════════════════════════

    private static List<Dependency> fromNames(SwaggerSpec.Endpoint ep) {
        List<Dependency> out = new ArrayList<>();
        List<ParamConstraint> params = candidates(ep);
        for (int i = 0; i < params.size(); i++) {
            for (int j = i + 1; j < params.size(); j++) {
                ParamConstraint a = params.get(i), b = params.get(j);
                if (!sameLevel(a, b) || !comparable(a, b)) continue;
                String[] pair = namedPair(a, b);
                if (pair != null) out.add(new Dependency(ep.key, pair[0], pair[1], null, Source.NAMING,
                        "名稱成對：" + lastName(a) + " / " + lastName(b)));
            }
        }
        return out;
    }

    /** 名稱只差在一組成對的字時，回傳 {小的一邊, 大的一邊}；否則 null。 */
    private static String[] namedPair(ParamConstraint a, ParamConstraint b) {
        List<String> ta = tokens(lastName(a)), tb = tokens(lastName(b));
        if (ta.size() != tb.size() || ta.isEmpty()) return null;
        int diff = -1;
        for (int k = 0; k < ta.size(); k++) {
            if (ta.get(k).equals(tb.get(k))) continue;
            if (diff >= 0) return null;
            diff = k;
        }
        if (diff < 0) return null;
        for (String[] pair : PAIRS) {
            if (ta.get(diff).equals(pair[0]) && tb.get(diff).equals(pair[1])) return new String[]{a.name, b.name};
            if (ta.get(diff).equals(pair[1]) && tb.get(diff).equals(pair[0])) return new String[]{b.name, a.name};
        }
        return null;
    }

    /** startDate → [start, date]；price_min → [price, min]。 */
    static List<String> tokens(String name) {
        List<String> out = new ArrayList<>();
        for (String part : name.replaceAll("([a-z0-9])([A-Z])", "$1 $2").split("[\\s_\\-]+"))
            if (!part.isBlank()) out.add(part.toLowerCase());
        return out;
    }

    // ════════════════════════════════════════════════════════════════════════
    // 共用
    // ════════════════════════════════════════════════════════════════════════

    /** 可以比大小的欄位：數字，或 date / date-time 字串。路徑參數和 header 不算。 */
    public static List<ParamConstraint> candidates(SwaggerSpec.Endpoint ep) {
        List<ParamConstraint> out = new ArrayList<>();
        for (ParamConstraint p : ParamRowValidator.rowParams(ep))
            if (("body".equals(p.in) || "query".equals(p.in)) && !p.array && kind(p) != null) out.add(p);
        return out;
    }

    private static boolean comparable(ParamConstraint a, ParamConstraint b) {
        String ka = kind(a), kb = kind(b);
        return ka != null && ka.equals(kb);
    }

    /** "number"、"date"、"date-time"；不能比大小是 null。 */
    static String kind(ParamConstraint p) {
        if ("integer".equals(p.type) || "number".equals(p.type)) return "number";
        if ("string".equals(p.type) && ("date".equals(p.format) || "date-time".equals(p.format))) return p.format;
        return null;
    }

    private static boolean sameLevel(ParamConstraint a, ParamConstraint b) {
        return a.in.equals(b.in) && prefix(a).equals(prefix(b));
    }

    /** body 欄位的上一層：address.city → "address."；schedule[].startPeriod → "schedule[]."；最上層是 ""。 */
    static String prefix(ParamConstraint p) {
        int dot = p.name.lastIndexOf('.');
        return dot < 0 ? "" : p.name.substring(0, dot + 1);
    }

    static String lastName(ParamConstraint p) {
        return p.name.substring(p.name.lastIndexOf('.') + 1).replace("[]", "");
    }

    private static String pairKey(Dependency d) {
        return d.endpointKey + "|" + (d.low.compareTo(d.high) < 0 ? d.low + "|" + d.high : d.high + "|" + d.low);
    }

    // ════════════════════════════════════════════════════════════════════════
    // 值的比較和調整（一格：整數 1、小數 0.01、日期 1 天）
    // ════════════════════════════════════════════════════════════════════════

    /** a 比 b 小是負數、相等是 0；不能比較（特殊值、格式不對）是 null。 */
    static Integer compare(ParamConstraint p, String a, String b) {
        if (a == null || b == null || SpecialValues.isToken(a) || SpecialValues.isToken(b)) return null;
        try {
            return switch (kind(p)) {
                case "number" -> new BigDecimal(a).compareTo(new BigDecimal(b));
                case "date" -> LocalDate.parse(a).compareTo(LocalDate.parse(b));
                case "date-time" -> OffsetDateTime.parse(a).compareTo(OffsetDateTime.parse(b));
                default -> null;
            };
        } catch (NumberFormatException | DateTimeParseException | NullPointerException e) {
            return null;
        }
    }

    /** value 加上 steps 格；不能計算是 null。 */
    static String shift(ParamConstraint p, String value, int steps) {
        if (value == null || SpecialValues.isToken(value)) return null;
        try {
            return switch (kind(p)) {
                case "number" -> {
                    BigDecimal v = new BigDecimal(value);
                    // integer 一格是 1；number 可以有小數，一格是 0.01，才會緊貼著邊界
                    BigDecimal step = "integer".equals(p.type) ? BigDecimal.ONE : new BigDecimal("0.01");
                    yield v.add(step.multiply(BigDecimal.valueOf(steps))).stripTrailingZeros().toPlainString();
                }
                case "date" -> inDateRange(LocalDate.parse(value).plusDays(steps).getYear()) ? LocalDate.parse(value).plusDays(steps).toString() : null;
                case "date-time" -> inDateRange(OffsetDateTime.parse(value).plusDays(steps).getYear()) ? OffsetDateTime.parse(value).plusDays(steps).toString() : null;
                default -> null;
            };
        } catch (NumberFormatException | DateTimeParseException | NullPointerException e) {
            return null;
        }
    }

    /** RFC 3339 的日期只能是 0000～9999 年；9999-12-31 加一天會變成 +10000-01-01，不是合法的日期。 */
    private static boolean inDateRange(int y) {
        return y >= 0 && y <= 9999;
    }

    /**
     * 讓一列符合依賴（基準列要符合關係、BCC 換一個值時不能順便違反關係，否則被拒絕的原因不是要測的那個值）：
     * 要測的欄位（和典型值不同的那個）不動，調整另一個；兩個都是典型值時把大的一邊設成小的一邊加一格。
     * 調整後的值也要符合那個欄位自己的約束，做不到就不改。
     * @param tested 這一列要測的欄位；不知道時傳 null，用「和典型值不同」判斷
     */
    public static Map<String, String> adjust(SwaggerSpec.Endpoint ep, List<Dependency> deps, Map<String, String> values, String tested) {
        Map<String, String> out = new LinkedHashMap<>(values);
        for (Dependency d : deps) {
            if (!d.endpointKey.equals(ep.key)) continue;
            ParamConstraint low = ep.param(d.low), high = ep.param(d.high);
            if (low == null || high == null) continue;
            String lv = out.get(low.name), hv = out.get(high.name);
            Integer c = compare(low, lv, hv);
            if (c == null || c < 0) continue;     // 已經 low < high
            boolean lowTested = low.name.equals(tested) || (tested == null && !lv.equals(ParamCandidateFinder.typical(low)));
            boolean highTested = high.name.equals(tested) || (tested == null && !hv.equals(ParamCandidateFinder.typical(high)));
            if (lowTested && highTested) continue;
            if (highTested) {
                String v = firstValid(low, shift(low, hv, -1), Boolean.TRUE.equals(d.strict) ? null : hv);
                if (v != null) out.put(low.name, v);
            } else {
                String v = firstValid(high, shift(high, lv, 1), Boolean.TRUE.equals(d.strict) ? null : lv);
                if (v != null) out.put(high.name, v);
            }
        }
        return out;
    }

    /**
     * Requires 候選：某個欄位的說明提到另一個欄位的 enum 值（例如 score 的說明寫「status 是 completed 時才能填」）。
     * 這一版只處理大小關係，這些只寫進報告、不產生測試列（Grent, Akimov &amp; Aniche 2021 也把 enum 值的提及記成候選）。
     */
    public static List<String> requiresCandidates(SwaggerSpec.Endpoint ep) {
        List<String> out = new ArrayList<>();
        List<ParamConstraint> all = ParamRowValidator.rowParams(ep);
        for (ParamConstraint owner : all) {
            if (owner.description == null || owner.description.isBlank()) continue;
            for (ParamConstraint other : all) {
                if (other == owner || other.enumValues.isEmpty() || !owner.in.equals(other.in)) continue;
                String name = lastName(other);
                if (!Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(name) + "(?![A-Za-z0-9_])").matcher(owner.description).find()) continue;
                for (String v : other.enumValues) {
                    if (v.length() < 2 || !Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(v) + "(?![A-Za-z0-9_])").matcher(owner.description).find()) continue;
                    out.add(ep.key + " " + owner.name + " 可能要求 " + other.name + " = " + v + "（說明：" + owner.description.trim() + "）");
                    break;
                }
            }
        }
        return out;
    }

    /**
     * 這一列違反的依賴；沒有違反是 null。調整過還是違反，表示這個組合不可能成立（例如開始日是最大的日期，
     * 結束日沒辦法更晚），正向列就不能送：被拒絕的原因是依賴，不是要測的那個值（Cohen, Dwyer &amp; Shi 2008 的限制）。
     */
    public static Dependency violated(SwaggerSpec.Endpoint ep, List<Dependency> deps, Map<String, String> values) {
        for (Dependency d : deps) {
            if (!d.endpointKey.equals(ep.key)) continue;
            ParamConstraint low = ep.param(d.low), high = ep.param(d.high);
            if (low == null || high == null) continue;
            Integer c = compare(low, values.get(low.name), values.get(high.name));
            if (c != null && (c > 0 || (c == 0 && Boolean.TRUE.equals(d.strict)))) return d;
        }
        return null;
    }

    private static String firstValid(ParamConstraint p, String... values) {
        for (String v : values) if (v != null && p.validate(v) == null) return v;
        return null;
    }
}
