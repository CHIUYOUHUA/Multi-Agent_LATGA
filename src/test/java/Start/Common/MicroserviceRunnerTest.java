package Start.Common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MicroserviceRunnerTest {

    private static final String FEATURE = """
            Feature: x

              Background:
                * url 'http://localhost:9101'

              #001
              @important @regression
              Scenario: one
                Given path '/a'

              #002
              Scenario Outline: two
                Given path '/b'
                Examples:
                  | v |
                  | 1 |
                  | 2 |
            """;

    @Test
    void everyScenarioGetsTheTargetTag() {
        String t = MicroserviceRunner.tag(FEATURE, "students");
        assertTrue(t.contains("  @important @regression @target-students\n  Scenario: one"), t);
        assertTrue(t.contains("  #002\n  @target-students\n  Scenario Outline: two"), t);
        assertEquals(2, t.split("@target-students", -1).length - 1);
    }

    @Test
    void rowsCountExamplesNotHeaders() {
        assertEquals(3, MicroserviceRunner.countRows(FEATURE));
    }
}
