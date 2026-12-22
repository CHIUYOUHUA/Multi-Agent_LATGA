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
    void eachEndpointGetsItsOwnCountAndTheyAddUpToTheTotal() {
        Karate.tools.SwaggerSpec spec = Karate.tools.SwaggerSpec.parse("""
                {"openapi":"3.0.0","paths":{
                  "/api/students":{"get":{"responses":{"200":{"description":"ok"}}},"post":{"responses":{"201":{"description":"ok"}}}},
                  "/api/students/{studentId}":{"delete":{"responses":{"204":{"description":"ok"}}},"put":{"responses":{"200":{"description":"ok"}}}}}}
                """);
        String feature = """
                Feature: students

                  Background:
                    * url 'http://localhost:9101'

                  #001
                  @target-students
                  Scenario Outline: list
                    Given path '/api/students'
                    When method get
                    @important @regression
                    Examples:
                      | page |
                      | 1 |
                    @medium
                    Examples:
                      | page |
                      | 0 |
                      | 2 |

                  #002
                  @important @regression
                  Scenario: create then delete
                    Given path '/api/students'
                    When method post
                    Given path '/api/students/' + id
                    When method delete

                  #003
                  @minor
                  Scenario: not in the Swagger
                    Given path '/api/teachers'
                    When method get
                """;
        java.util.List<CaseCounts.Operation> ops = CaseCounts.byOperation(feature, spec);
        java.util.Map<String, Integer> cases = new java.util.LinkedHashMap<>();
        ops.forEach(o -> cases.put(o.key(), o.levels().total()));
        assertEquals(3, cases.get("GET /api/students"));
        assertEquals(0, cases.get("POST /api/students"), "先建立再刪除算在最後的 DELETE");
        assertEquals(1, cases.get("DELETE /api/students/{studentId}"));
        assertEquals(0, cases.get("PUT /api/students/{studentId}"), "沒有案例的端點也列出來");
        assertEquals(1, cases.get(CaseCounts.OTHER));
        CaseCounts.Levels all = CaseCounts.levels(feature);
        assertEquals(all.total(), ops.stream().mapToInt(o -> o.levels().total()).sum());
        assertEquals(all.important(), ops.stream().mapToInt(o -> o.levels().important()).sum());
        assertEquals(all.medium(), ops.stream().mapToInt(o -> o.levels().medium()).sum());
        String f = CaseCounts.withHeader(feature, CaseCounts.header(all, ops));
        assertTrue(f.contains("  #   GET /api/students：共 3 個（重要 1、中等 2、次要 0）\n"), f);
        assertEquals(f, CaseCounts.withHeader(f, CaseCounts.header(all, ops)).replaceFirst("\n\n\n", "\n\n"), "重寫表頭不會重複");
    }

    @Test
    void scriptsWithoutLevelsOnlyGiveTheTotal() {
        CaseCounts.Levels l = CaseCounts.levels("Feature: x\n  Scenario: a\n  Scenario: b\n");
        assertEquals(2, l.unlabeled());
        assertEquals("共 2 個", l.describe());
    }
}
