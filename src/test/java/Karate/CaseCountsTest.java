package Karate;

import Karate.tools.CaseCounts;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CaseCountsTest {

    private static final String FEATURE = """
            Feature: students

              Background:
                * url 'http://localhost:9101'

              #001
              Scenario Outline: list
                Given path '/api/students'
                @important @regression
                Examples:
                  | page |
                  | 2 |
                @important @regression @known-issue
                Examples:
                  | page |
                  | -1 |
                @medium
                Examples:
                  | page |
                  | 0 |
                  | 1 |
                @minor @unconfirmed
                Examples:
                  | page |
                  | x |

              #002
              @important @regression @cross-service
              Scenario: one
                Given path '/a'
            """;

    @Test
    void countsEachLevelAndTheKnownIssues() {
        CaseCounts.Levels l = CaseCounts.levels(FEATURE);
        assertEquals(3, l.important());
        assertEquals(2, l.medium());
        assertEquals(1, l.minor());
        assertEquals(0, l.unlabeled());
        assertEquals(1, l.knownIssue());
        assertEquals(1, l.unconfirmed());
        assertEquals(6, l.total());
        assertEquals("共 6 個（重要 3、中等 2、次要 1）", l.describe());
    }

    @Test
    void headerGoesUnderTheFeatureLine() {
        String f = CaseCounts.withHeader(FEATURE, CaseCounts.header(CaseCounts.levels(FEATURE)));
        assertTrue(f.startsWith("""
                Feature: students

                  # 案例數：共 6 個（重要 3、中等 2、次要 1）
                  #   其中已知問題 1 個、基準列沒確認 1 個

                  Background:"""), f);
        assertEquals(6, CaseCounts.levels(f).total(), "加了表頭，案例數不變");
    }

    @Test
    void scriptsWithoutLevelsOnlyGiveTheTotal() {
        CaseCounts.Levels l = CaseCounts.levels("Feature: x\n  Scenario: a\n  Scenario: b\n");
        assertEquals(2, l.unlabeled());
        assertEquals("共 2 個", l.describe());
    }
}
