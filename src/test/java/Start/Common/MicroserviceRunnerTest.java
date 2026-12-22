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

    @Test
    void summaryAndLogListCasesPerEndpointAndPerDependencyEdge() throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode summary = (com.fasterxml.jackson.databind.node.ObjectNode)
                new com.fasterxml.jackson.databind.ObjectMapper().readTree("""
                {"targets":[{"name":"students","scenarios":10,"levels":{"important":3,"medium":4,"minor":3},
                             "endpoints":[{"endpoint":"GET /a","cases":6,"levels":{"important":2,"medium":2,"minor":2}},
                                          {"endpoint":"POST /a","cases":4,"levels":{"important":1,"medium":2,"minor":1}}]},
                            {"name":"gateway","scenarios":5,"levels":{"important":1,"medium":2,"minor":2}}],
                 "crossService":{"scenarios":{"cross-service":7},"edgeCounts":{"total":4,"references":3,"calls":1},"calls":["a.GET /a → n（呼叫）"],
                   "relations":{"cross-service":[{"relation":"a 的 x → b /b/{x}","cases":4},
                                                 {"relation":"a 的 y → c /c/{y}","cases":3},
                                                 {"relation":"a 的 z → c /c/{z}","cases":0,"note":"不產生"}]}}}
                """);
        java.util.List<String> log = new java.util.ArrayList<>();
        MicroserviceRunner.counts(summary, log::add);
        com.fasterxml.jackson.databind.JsonNode c = summary.path("counts");
        assertEquals(22, c.path("total").asInt());
        assertEquals(3, c.path("scripts").size());
        assertEquals(3, c.path("scripts").get(2).path("relations").size());
        assertEquals(2, c.path("scripts").get(0).path("endpoints").size());
        assertTrue(log.contains("  students：10 個（重要 3、中等 4、次要 3），2 個端點"), log.toString());
        assertTrue(log.contains("    6 個：GET /a（重要 2、中等 2、次要 2）"), log.toString());
        assertTrue(log.contains("  cross-service：7 個，4 條相依邊（參照 3、呼叫 1）"), log.toString());
        assertTrue(log.contains("    0 個：a 的 z → c /c/{z}（不產生）"), log.toString());
        assertTrue(log.contains("    0 個：a.GET /a → n（呼叫），只記錄、不產生測試"), log.toString());
        assertTrue(log.contains("    4 個：a 的 x → b /b/{x}"), log.toString());
        assertTrue(log.contains("  全部共 22 個"), log.toString());
    }

    private static Karate.micro.MicroTargets.Target target(String name, int port) {
        String swagger = "{\"openapi\":\"3.0.0\",\"servers\":[{\"url\":\"http://localhost:" + port + "\"}],"
                + "\"paths\":{\"/api/" + name + "\":{\"get\":{\"responses\":{\"200\":{\"description\":\"ok\"}}}}}}";
        return Karate.micro.MicroTargets.target(name, name + ".json", swagger, null);
    }

    private static final String SCRIPT = """
            Feature: x

              Scenario Outline: list
                Given path '/a'
                @important @regression
                Examples:
                  | v |
                  | 1 |
                @minor
                Examples:
                  | v |
                  | 2 |
                  | 3 |
            """;

    @Test
    void targetsAreGeneratedAtTheSameTimeAndKeepTheirOrder() throws Exception {
        java.util.List<Karate.micro.MicroTargets.Target> targets = java.util.List.of(
                target("gateway", 9100), target("students", 9101), target("courses", 9102));
        java.util.concurrent.atomic.AtomicInteger running = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger most = new java.util.concurrent.atomic.AtomicInteger();
        java.util.Set<String> overlapping = java.util.concurrent.ConcurrentHashMap.newKeySet();
        java.util.Map<String, Integer> sizes = new java.util.concurrent.ConcurrentHashMap<>();
        MicroserviceRunner.TargetGenerator fake = (files, prompt, related) -> {
            String name = files.get(0).getFileName().replace(".json", "");
            most.accumulateAndGet(running.incrementAndGet(), Math::max);
            try {
                Thread.sleep(name.equals("gateway") ? 300 : 100);       // gateway 最慢，最後完成
                // 送請求的部分排隊：不同對象不能同時在裡面
                Karate.micro.RequestGate.run(() -> {
                    overlapping.add(name);
                    sizes.merge("max", overlapping.size(), Math::max);
                    try { Thread.sleep(20); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    overlapping.remove(name);
                });
            } finally {
                running.decrementAndGet();
            }
            return new Karate.KarateGeneratorGPT.Output(SCRIPT.replace("Feature: x", "Feature: " + name), null, null);
        };
        java.util.List<String> log = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        java.util.List<MicroserviceRunner.TargetRun> runs = MicroserviceRunner.generateAll(targets, null, java.util.Map.of(),
                fake, 3, log::add, url -> null);
        assertEquals(3, most.get(), "三份同時產生");
        assertEquals(1, sizes.get("max"), "送請求時一次一份");
        assertEquals(java.util.List.of("gateway", "students", "courses"), runs.stream().map(r -> r.target().name()).toList(),
                "順序和原本一樣，不是完成的順序");
        assertTrue(runs.get(0).feature().startsWith("Feature: gateway"));
        assertEquals(3, runs.get(1).levels().total());
        assertEquals(1, runs.get(1).levels().important());
        assertTrue(log.stream().anyMatch(l -> l.startsWith("  students 完成：共 3 個（重要 1、中等 0、次要 2）")), log.toString());
        assertTrue(log.stream().filter(l -> l.matches("^\\[\\d/3] 產生 \\S+ 的測試.*")).count() == 3, log.toString());
    }

    @Test
    void oneFailureStopsTheOthers() {
        java.util.List<Karate.micro.MicroTargets.Target> targets = java.util.List.of(target("students", 9101), target("courses", 9102));
        java.util.concurrent.atomic.AtomicBoolean interrupted = new java.util.concurrent.atomic.AtomicBoolean();
        MicroserviceRunner.TargetGenerator fake = (files, prompt, related) -> {
            if (files.get(0).getFileName().startsWith("students")) throw new IllegalStateException("LLM 沒回應");
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException e) {
                interrupted.set(true);
                throw e;
            }
            return null;
        };
        long start = System.currentTimeMillis();
        Exception e = assertThrows(IllegalStateException.class, () -> MicroserviceRunner.generateAll(targets, null,
                java.util.Map.of(), fake, 2, null, url -> null));
        assertEquals("LLM 沒回應", e.getMessage());
        assertTrue(System.currentTimeMillis() - start < 5_000, "沒有等另一份做完");
        long until = System.currentTimeMillis() + 2_000;
        while (!interrupted.get() && System.currentTimeMillis() < until) Thread.onSpinWait();
        assertTrue(interrupted.get(), "另一份被停掉");
    }

    @Test
    void noScriptIsAnError() {
        Exception e = assertThrows(IllegalStateException.class, () -> MicroserviceRunner.generateAll(
                java.util.List.of(target("students", 9101)), null, java.util.Map.of(),
                (files, prompt, related) -> null, 4, null, url -> null));
        assertEquals("students 沒有產生 .feature", e.getMessage());
    }
}
