package Karate;

import Karate.tools.ParamCandidateFinder;
import Karate.tools.ParamCandidateFinder.Candidate;
import Karate.tools.ParamCandidateFinder.Kind;
import Karate.tools.SpecialValues;
import Karate.tools.SwaggerConstraintAnalyzer.ParamConstraint;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** 參數規則表逐列驗證：每一列的值都要出現在候選值裡，而且分類正確。 */
class ParamRulesTest {

    private static ParamConstraint param(String name, String in, boolean required, String type, Double min, Double max,
                                         Integer minLen, Integer maxLen, String pattern, String format) {
        return new ParamConstraint(name, in, required, type, List.of(), min, max, minLen, maxLen, pattern,
                format, false, false, null, null);
    }

    private static ParamConstraint number(String type, Double min, Double max, String format) {
        return param("count", "query", false, type, min, max, null, null, null, format);
    }

    private static ParamConstraint text(String name, Integer minLen, Integer maxLen) {
        return param(name, "query", false, "string", null, null, minLen, maxLen, null, null);
    }

    private static Map<String, Kind> kinds(ParamConstraint p) {
        return ParamCandidateFinder.find(p).stream().collect(Collectors.toMap(Candidate::value, Candidate::kind));
    }

    private static void expect(Map<String, Kind> c, Kind kind, String... values) {
        for (String v : values) assertEquals(kind, c.get(v), "值 " + (v.length() > 20 ? "長度 " + v.length() : v));
    }

    /** 這個參數的測試值剛好是這些，一個都不能多。 */
    private static void exactly(ParamConstraint p, String... values) {
        assertEquals(java.util.Set.of(values), kinds(p).keySet());
    }

    // ── 有邊界：正常、下邊界、上邊界、低於下邊界、超過上邊界、異常，共六個 ──

    @Test
    void numberWithBothBounds() {
        ParamConstraint p = number("integer", 1.0, 99.0, null);
        exactly(p, "50", "1", "99", "0", "100", "abc");
        Map<String, Kind> c = kinds(p);
        expect(c, Kind.VALID, "50", "1", "99");
        expect(c, Kind.INVALID, "0", "100", "abc");
    }

    @Test
    void numberWithOnlyLowerBound() {
        ParamConstraint p = number("integer", 1.0, null, null);
        exactly(p, "50", "1", "2147483647", "0", "2147483648", "abc");
        expect(kinds(p), Kind.EXPECT_REJECT, "2147483648");
    }

    @Test
    void numberWithOnlyUpperBound() {
        ParamConstraint p = number("integer", null, 99.0, null);
        exactly(p, "50", "-2147483648", "99", "-2147483649", "100", "abc");
        expect(kinds(p), Kind.EXPECT_REJECT, "-2147483649");
    }

    @Test
    void numberWithoutBounds() {
        ParamConstraint p = number("integer", null, null, null);
        exactly(p, "50", "-2147483647", "2147483647", "-2147483649", "2147483648", "abc");
        expect(kinds(p), Kind.EXPECT_REJECT, "-2147483649", "2147483648");
    }

    @Test
    void declaredIntFormatMakesOverflowInvalid() {
        Map<String, Kind> c = kinds(number("integer", null, null, "int32"));
        expect(c, Kind.INVALID, "2147483648", "-2147483649");
        c = kinds(number("integer", null, null, "int64"));
        expect(c, Kind.VALID, "9223372036854775807");
        expect(c, Kind.INVALID, "9223372036854775808");
    }

    @Test
    void decimalRange() {
        exactly(number("number", 0.0, 1.0, null), "0.5", "0", "1", "-0.01", "1.01", "abc");
    }

    @Test
    void textWithLengthRange() {
        ParamConstraint p = text("code", 3, 10);
        exactly(p, "abcdef", "aaa", "a".repeat(10), "aa", "a".repeat(11), "' OR 1=1");
        expect(kinds(p), Kind.INVALID, "aa", "a".repeat(11));
    }

    @Test
    void textWithOnlyMaxLengthHasNoLowerOutsideValue() {
        ParamConstraint p = text("code", null, 10);
        exactly(p, "abcde", "a", "a".repeat(10), "a".repeat(11), "' OR 1=1");
    }

    @Test
    void textWithOnlyMinLength() {
        ParamConstraint p = text("code", 3, null);
        exactly(p, "abcdefgh", "aaa", "a".repeat(255), "aa", "a".repeat(256), "' OR 1=1");
        expect(kinds(p), Kind.EXPECT_REJECT, "a".repeat(256));
    }

    @Test
    void textWithoutLength() {
        ParamConstraint p = text("note", null, null);
        exactly(p, "abcdefghij", "a", "a".repeat(255), "", "a".repeat(256), "' OR 1=1");
        expect(kinds(p), Kind.EXPECT_REJECT, "", "a".repeat(256), "' OR 1=1");
    }

    @Test
    void bodyFieldsUseNullAsTheAbnormalValueAndRequiredAddsMissing() {
        Map<String, Kind> optional = kinds(param("note", "body", false, "string", null, null, null, null, null, null));
        expect(optional, Kind.EXPECT_REJECT, SpecialValues.NULL);
        assertFalse(optional.containsKey(SpecialValues.MISSING), "選填的不帶由物件規則的最小物件涵蓋");

        Map<String, Kind> required = kinds(param("note", "body", true, "string", null, null, null, null, null, null));
        expect(required, Kind.INVALID, SpecialValues.NULL, SpecialValues.MISSING);
    }

    @Test
    void emptyStringIsNotOfferedForPathOrHeader() {
        assertFalse(kinds(param("note", "path", true, "string", null, null, null, null, null, null)).containsKey(""));
        assertFalse(kinds(param("note", "header", false, "string", null, null, null, null, null, null)).containsKey(""));
    }

    @Test
    void semanticTextByName() {
        Map<String, Kind> c = kinds(text("email", null, null));
        expect(c, Kind.VALID, "a@b.com", "a@b.co", "a".repeat(248) + "@b.com");
        expect(c, Kind.EXPECT_REJECT, "userexample.com");
        assertEquals("a@b.com", ParamCandidateFinder.typical(text("email", null, null)));

        c = kinds(param("email", "query", false, "string", null, null, null, null, null, "email"));
        expect(c, Kind.INVALID, "userexample.com");

        c = kinds(text("phone", null, null));
        expect(c, Kind.VALID, "0912345678");
        expect(c, Kind.EXPECT_REJECT, "09abc45678");

        assertEquals("王小明", ParamCandidateFinder.typical(text("userName", null, null)));
        expect(kinds(text("userName", null, null)), Kind.EXPECT_REJECT, "' OR 1=1");
    }

    @Test
    void semanticFieldsHaveOneNormalValue() {
        ParamConstraint name = param("userName", "body", false, "string", null, null, 1, 50, null, null);
        assertEquals(1, ParamCandidateFinder.find(name).stream().filter(c -> ParamCandidateFinder.NORMAL.equals(c.partition())).count());
        assertEquals("王小明", ParamCandidateFinder.typical(name));

        // 語意樣本放不進約束時，正常值才用一般文字
        ParamConstraint longName = param("userName", "body", false, "string", null, null, 8, 50, null, null);
        assertNotEquals("王小明", ParamCandidateFinder.typical(longName));
        assertNull(longName.validate(ParamCandidateFinder.typical(longName)));
    }

    @Test
    void pathIdHasSixValues() {
        ParamConstraint p = param("id", "path", true, "integer", null, null, null, null, null, null);
        exactly(p, "50", "1", "2147483647", "0", "2147483648", "abc");
        Map<String, Kind> c = kinds(p);
        expect(c, Kind.NOT_FOUND_GUESS, "0", "2147483648");
        expect(c, Kind.INVALID, "abc");
    }

    @Test
    void idWithMinimumKeepsRuleViolationInvalid() {
        Map<String, Kind> c = kinds(param("orderId", "path", true, "integer", 1.0, null, null, null, null, null));
        expect(c, Kind.INVALID, "0");
    }

    @Test
    void productCodePattern() {
        ParamConstraint p = param("code", "path", true, "string", null, null, null, null, "^P-\\d{5}$", null);
        exactly(p, "P-12345", "P-00000", "P-99999", "P-1234", "P-123455", "12345");
    }

    @Test
    void patternWeCannotReadFallsBackToSamples() {
        Map<String, Kind> c = kinds(param("code", "query", false, "string", null, null, null, null, "^(AB|CD)$", null));
        assertTrue(c.containsKey("AB"));
        expect(c, Kind.INVALID, "!!invalid!!");
    }

    @Test
    void dateWithoutRange() {
        ParamConstraint p = param("day", "query", false, "string", null, null, null, null, null, "date");
        exactly(p, "2020-06-15", "1970-01-01", "9999-12-31", "0000-01-01", "10000-01-01", "2024-13-01");
    }

    // ── 沒有邊界：等價劃分和列舉 ──

    @Test
    void booleanValues() {
        exactly(param("active", "query", false, "boolean", null, null, null, null, null, null), "true", "false", "yes");
    }

    @Test
    void enumListsItsClasses() {
        ParamConstraint p = new ParamConstraint("kind", "query", false, "string", List.of("a", "b", "c"), null, null, null, null, null);
        exactly(p, "a", "b", "c", "notInEnumValue", "A", "1");
    }

    /** 不在 enum 的值要有格式不同的代表：真實 API 對「字母代碼」和「數字代碼」的反應可能不一樣。 */
    @Test
    void enumOfCodesAlsoTriesOtherCharacters() {
        ParamConstraint p = new ParamConstraint("countryCode", "path", true, "string", List.of("US", "DE", "JP"), null, null, null, null, null);
        Map<String, Kind> c = kinds(p);
        expect(c, Kind.INVALID, "notInEnumValue", "us", "12");
        ParamConstraint digits = new ParamConstraint("code", "query", false, "string", List.of("100", "200"), null, null, null, null, null);
        expect(kinds(digits), Kind.INVALID, "abc");
    }

    /** 數字的 enum：範圍內但不在 enum、低於下邊界、超過上邊界，各一個。 */
    @Test
    void numericEnumKeepsItsBoundaries() {
        ParamConstraint p = new ParamConstraint("offset", "query", false, "integer", List.of("-12", "0", "12"), -12.0, 12.0, null, null, null);
        exactly(p, "-12", "0", "12", "notInEnumValue", "-11", "-13", "13");
        // 沒寫範圍：用 enum 的最小、最大值
        ParamConstraint noRange = new ParamConstraint("days", "query", false, "integer", List.of("0", "1", "2"), null, null, null, null, null);
        expect(kinds(noRange), Kind.INVALID, "-1", "3");
    }

    @Test
    void freePathStringUsesEnumeration() {
        ParamConstraint p = param("name", "path", true, "string", null, null, null, null, null, null);
        assertTrue(ParamCandidateFinder.usesEnumeration(p));
        exactly(p, "abcdefghij", "12345", "nonexistent-zzz-999");
    }

    @Test
    void specialValuesAreNotOfferedForPathOrHeader() {
        for (String in : List.of("path", "header")) {
            Map<String, Kind> c = kinds(param("x", in, true, "string", null, null, null, null, null, null));
            for (String v : List.of(SpecialValues.MISSING, SpecialValues.NULL, SpecialValues.BLANK, "' OR 1=1"))
                assertFalse(c.containsKey(v), in + " " + v);
        }
        assertEquals("abcdefghij", ParamCandidateFinder.typical(param("note", "body", false, "string", null, null, null, null, null, null)));
    }
}
