package Karate.tools;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 依賴列的「一格」：integer 是 1，number 是 0.01（值剛好是整數也一樣），日期是 1 天 */
class ParamDependenciesStepTest {

    private static SwaggerConstraintAnalyzer.ParamConstraint param(String type, String format) {
        SwaggerSpec spec = SwaggerSpec.parse("{\"openapi\":\"3.0.0\",\"paths\":{\"/p\":{\"get\":{\"parameters\":[{\"name\":\"v\",\"in\":\"query\",\"schema\":{\"type\":\""
                + type + "\"" + (format == null ? "" : ",\"format\":\"" + format + "\"") + "}}],\"responses\":{\"200\":{\"description\":\"ok\"}}}}}}");
        return spec.endpoints().iterator().next().param("v");
    }

    @Test
    void oneStepFollowsTheType() {
        assertEquals("9", ParamDependencies.shift(param("integer", null), "10", -1));
        assertEquals("9.99", ParamDependencies.shift(param("number", null), "10", -1));
        assertEquals("2.51", ParamDependencies.shift(param("number", null), "2.5", 1));
        assertEquals("2020-06-16", ParamDependencies.shift(param("string", "date"), "2020-06-15", 1));
    }
}
