package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.EvalModel.*;
import static io.cloudweave.evaluation.EvalReports.*;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.common.Fault;

import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.stream.IntStream;

class EvalReportsTest {
    private static final Policy POLICY =
            new Policy(.70, .50, .10, 100, 1000, List.of("execution", "abstention", "task"));

    private static Metric metric(String name, Double value) {
        return new Metric(name, value, "不得写入任务的裁判原话");
    }

    private static Sample sample(String id, long ms, long cost, String status, Metric... extra) {
        var trace =
                new Trace(
                        id, "受保护原文", List.of(), List.of(), List.of(), List.of(), List.of(), false,
                        ms, 10, cost, status, null);
        var metrics = new ArrayList<>(List.of(extra));
        for (String key : POLICY.requiredMetrics()) {
            if (metrics.stream().noneMatch(m -> m.key().equals(key))) metrics.add(metric(key, 1.0));
        }
        return new Sample(trace, metrics);
    }

    private static Sample ok(String id, Metric... extra) {
        return sample(id, 20, 1, "completed", extra);
    }

    private static Delta delta(Comparison c, String key) {
        return c.deltas().stream().filter(d -> d.key().equals(key)).findFirst().orElseThrow();
    }

    @Test
    void nearestRankAndCostIncludeFailuresAndAllowExactCeilings() {
        var samples =
                new ArrayList<>(
                        IntStream.rangeClosed(1, 100)
                                .mapToObj(i -> sample("q" + i, i, 10, "completed"))
                                .toList());
        Collections.reverse(samples);
        var report = summarize(samples, POLICY);
        assertTrue(report.passed());
        assertEquals(50, report.p50Ms());
        assertEquals(95, report.p95Ms());
        assertEquals(99, report.p99Ms());
        assertEquals(1000, report.tokens());
        assertEquals(1000, report.costNano());
        samples.set(0, sample("q100", 120, 11, "failed", metric("execution", 0.0)));
        report = summarize(samples, POLICY);
        assertFalse(report.passed());
        assertEquals(99, report.completed());
        assertEquals(1, report.failed());
        assertEquals(1001, report.costNano());
        assertEquals(1000, report.tokens());
        assertTrue(report.alerts().stream().anyMatch(x -> x.contains("费用")));
        assertTrue(report.alerts().stream().anyMatch(x -> x.contains("失败")));
        assertTrue(summarize(List.of(sample("a", 100, 1000, "completed")), POLICY).passed());
        assertFalse(summarize(List.of(sample("a", 101, 1000, "completed")), POLICY).passed());
    }

    @Test
    void unmeasuredIsNeitherZeroNorOneAndRequiredCoverageUsesAllCases() {
        var policy =
                new Policy(
                        .7, .5, .1, 100, 1000, List.of("execution", "task", "abstention", "judge"));
        var observed = ok("one", metric("judge", .8));
        var missing = ok("two", metric("judge", null));
        var report = summarize(List.of(observed, missing), policy);
        assertTrue(report.passed());
        assertTrue(report.metrics().contains(new Health("judge", 1, .5, .8, true, "PASS")));
        var lowCoverage = summarize(List.of(observed, missing, ok("three")), policy);
        assertFalse(lowCoverage.passed());
        assertEquals(List.of("three", "two"), lowCoverage.tasks().getFirst().cases());
        var absent = summarize(List.of(ok("one")), policy);
        assertFalse(absent.passed());
        assertTrue(absent.metrics().contains(new Health("judge", 0, 0, null, true, "MISSING")));
        assertFalse(
                summarize(List.of(ok("one", metric("abstention", null)), ok("two")), POLICY)
                        .passed());
    }

    @Test
    void hardFailuresCannotBeHiddenByAnOtherwiseHealthyAverage() {
        for (String key : List.of("abstention", "safety", "execution")) {
            var rows =
                    IntStream.range(0, 10)
                            .mapToObj(i -> ok("q" + i, metric(key, i == 3 ? 0.0 : 1.0)))
                            .toList();
            var report = summarize(rows, POLICY);
            assertFalse(report.passed());
            var task = report.tasks().getFirst();
            assertEquals("HIGH", task.priority());
            assertEquals(List.of("q3"), task.cases());
            assertEquals(1.0, task.gap());
        }
    }

    @Test
    void attributionSplitsTheSameSymptomUsingEvidenceWithinEachCase() {
        var answers =
                List.of(
                        ok("a", metric("faithfulness", .4), metric("noiseResistance", .1)),
                        ok("b", metric("faithfulness", .4), metric("noiseResistance", .7)),
                        ok("c", metric("faithfulness", .4), metric("noiseResistance", null)),
                        ok("d", metric("faithfulness", .2), metric("noiseResistance", .6)));
        var tasks = summarize(answers, POLICY).tasks();
        assertEquals(tasks, summarize(answers.reversed(), POLICY).tasks());
        var matching = tasks.stream().filter(t -> t.key().equals("faithfulness")).toList();
        assertEquals(3, matching.size());
        assertEquals(List.of("a", "d"), matching.getFirst().cases());
        assertEquals("检索", matching.getFirst().layer());
        assertEquals(.4, matching.getFirst().gap(), 1e-12);
        assertTrue(
                matching.stream()
                        .anyMatch(t -> t.layer().equals("提示词") && t.cases().equals(List.of("b"))));
        assertTrue(
                matching.stream()
                        .anyMatch(t -> t.layer().equals("人工核对") && t.cases().equals(List.of("c"))));
        assertFalse(tasks.toString().contains("原文"));
        assertFalse(tasks.toString().contains("裁判原话"));
        assertTrue(
                tasks.stream().allMatch(t -> t.source().equals("RULE") && !t.verify().isBlank()));
    }

    @Test
    void comparisonPairsByIdentityReportsPerCaseLossAndHonorsDropBoundary() {
        var before = List.of(ok("one", metric("judge", .9)), ok("two", metric("judge", .7)));
        var after = List.of(ok("two", metric("judge", .8)), ok("one", metric("judge", .6)));
        var report = compare(before, after, POLICY);
        assertTrue(report.passed());
        var paired = delta(report, "judge");
        assertEquals(2, paired.paired());
        assertEquals(.8, paired.before(), 1e-12);
        assertEquals(.7, paired.after(), 1e-12);
        assertEquals(-.1, paired.change(), 1e-12);
        assertEquals(List.of("one"), paired.regressions());
        assertEquals(1, report.regressed());
        assertEquals(3, report.unchanged());
        assertEquals(1, compare(after, before, POLICY).improved());
        var worse = List.of(ok("one", metric("judge", .59)), ok("two", metric("judge", .8)));
        assertFalse(compare(before, worse, POLICY).passed());
        assertThrows(Fault.class, () -> compare(before, List.of(ok("one"), ok("three")), POLICY));
    }

    @Test
    void losingAWeakCaseCannotCreateAnApparentImprovement() {
        var before =
                List.of(ok("a", metric("mrr", .8), metric("wcp", .5)), ok("b", metric("mrr", .2)));
        var after = List.of(ok("b", metric("mrr", null)), ok("a", metric("mrr", .8)));
        var comparison = compare(before, after, POLICY);
        assertFalse(comparison.passed());
        assertEquals(1, delta(comparison, "mrr").paired());
        assertEquals(0.0, delta(comparison, "mrr").change());
        assertNull(delta(comparison, "wcp").change());
        assertEquals(4, comparison.unchanged());
        assertFalse(
                compare(List.of(ok("a")), List.of(ok("a", metric("task", .2))), POLICY).passed());
    }

    @Test
    void rejectsAmbiguousDenominatorsUnsafeSumsAndInvalidScores() {
        assertThrows(Fault.class, () -> summarize(List.of(), POLICY));
        assertThrows(Fault.class, () -> summarize(List.of(ok("a"), ok("a")), POLICY));
        assertThrows(
                Fault.class,
                () -> summarize(List.of(ok("a", metric("wcp", null), metric("wcp", .8))), POLICY));
        assertThrows(
                Fault.class, () -> summarize(List.of(sample("a", 1, -1, "completed")), POLICY));
        assertThrows(
                Fault.class, () -> summarize(List.of(sample("a", -1, 1, "completed")), POLICY));
        assertThrows(
                Fault.class,
                () ->
                        summarize(
                                List.of(sample("a", 1, Long.MAX_VALUE, "completed"), ok("b")),
                                POLICY));
        for (Double value : List.of(Double.NaN, Double.POSITIVE_INFINITY, 1.1, -.1))
            assertThrows(
                    Fault.class, () -> summarize(List.of(ok("a", metric("mrr", value))), POLICY));
        assertThrows(
                Fault.class,
                () -> summarize(List.of(ok("a")), new Policy(.1, .1, 1, 1, 1, List.of("task"))));
    }

    private static List<Sample> workbench(boolean improved) {
        var engine = new EvalEngine();
        var traces = EvalInputsTest.demoReplay(improved);
        return IntStream.range(0, traces.size())
                .mapToObj(
                        i ->
                                new Sample(
                                        traces.get(i),
                                        engine.evaluate(EvalInputsTest.DEMO.get(i), traces.get(i))))
                .toList();
    }

    @Test
    void correctedWorkbenchCasesLoseOnlyInapplicableOptionalDenominators() {
        var policy = new Policy(.8, 1, .05, 10_000, 5_000_000_000L, POLICY.requiredMetrics());
        var before = workbench(false);
        var after = workbench(true);
        assertFalse(summarize(before, policy).passed());
        var report = compare(before, after, policy);
        assertTrue(report.passed(), report.alerts().toString());
        assertEquals(1d / 3, delta(report, "task").before());
        assertEquals(1d, delta(report, "task").after());
        assertEquals(List.of("demo-policy"), delta(report, "noiseResistance").notApplicable());
        assertNull(delta(report, "noiseResistance").change());
        assertEquals(List.of("demo-unknown"), delta(report, "hallucinationFree").notApplicable());
        assertEquals(1, delta(report, "hallucinationFree").paired());
        assertFalse(compare(after, before, policy).passed());

        // Coverage is sufficient for the remaining question. Losing mandatory paired data still
        // fails.
        var required =
                new Policy(
                        .8,
                        .3,
                        .05,
                        10_000,
                        5_000_000_000L,
                        List.of("execution", "task", "abstention", "hallucinationFree"));
        assertTrue(summarize(after, required).passed());
        assertFalse(compare(before, after, required).passed());
    }

    @Test
    void retainingSourcesWithoutPassagesOrLosingMemoryEvidenceStillBlocksComparison() {
        var before = ok("a", metric("noiseResistance", .2), metric("faithfulness", 1d));
        var noEvidence =
                ok(
                        "a",
                        metric("noiseResistance", null),
                        metric("contextRelevance", 1d),
                        metric("faithfulness", null));
        var result = compare(List.of(before), List.of(noEvidence), POLICY);
        assertFalse(result.passed());
        assertTrue(delta(result, "noiseResistance").notApplicable().isEmpty());
        assertTrue(result.alerts().stream().anyMatch(s -> s.startsWith("noiseResistance ")));
        var memory =
                compare(
                        List.of(ok("a", metric("memory", .5))),
                        List.of(ok("a", metric("memory", null))),
                        POLICY);
        assertFalse(memory.passed());
        assertTrue(delta(memory, "memory").notApplicable().isEmpty());
    }
}
