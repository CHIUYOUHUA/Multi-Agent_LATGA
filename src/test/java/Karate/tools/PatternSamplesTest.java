package Karate.tools;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** pattern 產生的樣本都要符合 pattern 本身；列舉字元的類別（[12]、[A-Z0-9]）也要能產生，否則整個端點的參數列都會被拒絕。 */
class PatternSamplesTest {

    @Test
    void samplesMatchThePatternIncludingListedCharacterClasses() {
        for (String pattern : List.of("^\\d{3}-[12]$", "^P-\\d{5}$", "^[A-Z]{2}\\d{3}$", "^[A-Z0-9]{4}$", "^[0-9+\\-]{6,20}$", "^[abc]x$")) {
            PatternSamples s = PatternSamples.of(pattern);
            assertNotNull(s, pattern);
            for (String v : List.of(s.typical, s.lowest, s.highest, s.nearHighest()))
                assertTrue(v.matches(pattern), pattern + " 產生了不符合的值 " + v);
        }
        assertEquals("P-12345", PatternSamples.of("^P-\\d{5}$").typical, "原本支援的寫法結果不變");
        assertEquals("BC", PatternSamples.of("^[A-Z]{2}$").typical);
    }

    @Test
    void unsupportedSyntaxStillFallsBack() {
        for (String pattern : List.of("^(a|b)$", "^[^0-9]+$", "^a.b$"))
            assertNull(PatternSamples.of(pattern), pattern);
    }

    @Test
    void aParamWithAListedClassGetsATypicalValue() {
        SwaggerConstraintAnalyzer.ParamConstraint semester = new SwaggerConstraintAnalyzer.ParamConstraint(
                "semester", "body", true, "string", new java.util.ArrayList<>(), null, null, null, null, "^\\d{3}-[12]$");
        String typical = ParamCandidateFinder.typical(semester);
        assertNotNull(typical);
        assertTrue(typical.matches("^\\d{3}-[12]$"), typical);
    }
}
