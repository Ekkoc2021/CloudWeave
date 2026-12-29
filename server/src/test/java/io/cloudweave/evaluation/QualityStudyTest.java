package io.cloudweave.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalModel.*;
import io.cloudweave.evaluation.EvalRecords.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class QualityStudyTest {
    private final UUID suite = UUID.randomUUID(), release = UUID.randomUUID();
    private final EvaluationContext empty = new EvaluationContext(null, List.of());
    private final ReliabilityModule reliability = new ReliabilityModule();

    private Detail attempt(UUID target, double task) {
        var job =
                new Job(
                        UUID.randomUUID(),
                        "sample",
                        suite,
                        "LIVE",
                        "alpha",
                        target,
                        null,
                        null,
                        "COMPLETED",
                        1,
                        1,
                        1,
                        null,
                        null,
                        null);
        var t =
                new Trace(
                        "q",
                        "ok",
                        null,
                        null,
                        List.of(),
                        null,
                        null,
                        false,
                        30,
                        100,
                        0,
                        "completed",
                        UUID.randomUUID());
        var s =
                new Sample(
                        t,
                        List.of(
                                new Metric("task", task, ""),
                                new Metric("execution", 1d, ""),
                                new Metric("abstention", 1d, "")));
        return new Detail(
                job,
                List.of(s),
                new EvalReports.Report(
                        1, 1, 0, 100, 0, 30, 30, 30, true, List.of(), List.of(), List.of()),
                List.of());
    }

    private Assessment check(Detail a, Detail b, Long price) {
        return reliability.assess(
                new ReliabilityModule.Input(2, 1, .9, 200L, price),
                new EvaluationContext(null, List.of(a, b)));
    }

    @Test
    void failedAttemptStillCountsInBudget() {
        var result = check(attempt(release, 1), attempt(release, 0), null);
        assertFalse(result.passed());
        assertEquals(1d, result.metrics().get("至少一次通过"));
        assertEquals(0d, result.metrics().get("全部通过率"));
        assertEquals(200d, result.metrics().get("每次成功 Token"));
        assertFalse(result.metrics().containsKey("工具序列完全一致率"));
    }

    @Test
    void missingPriceCannotPassMoneyGate() {
        var a = attempt(release, 1);
        var b = attempt(release, 1);
        assertTrue(check(a, b, null).passed());
        assertFalse(check(a, b, 500L).passed());
        assertThrows(Fault.class, () -> check(a, a, null));
        assertThrows(Fault.class, () -> check(a, attempt(UUID.randomUUID(), 1), null));
    }

    @Test
    void expiredEvidenceIsNotCurrent() {
        var facts = new FactModule(null);
        var input = (FactModule.Input) facts.example();
        assertFalse(facts.assess(input, empty).passed());
        assertThrows(
                Fault.class,
                () ->
                        facts.assess(
                                new FactModule.Input(input.asOf().plusDays(1), input.cases(), 1),
                                empty));
    }

    @Test
    void verdictAndSourceAreDifferent() {
        var facts = new FactModule(null);
        var input = (FactModule.Input) facts.example();
        var rows = new ArrayList<>(input.cases());
        var t = rows.get(1);
        rows.set(
                1,
                new FactModule.Case(
                        t.id(),
                        t.group(),
                        t.toolState(),
                        t.claim(),
                        t.validUntil(),
                        t.expected(),
                        t.requiredSource(),
                        "CONTRADICTED:wrong"));
        var r = facts.assess(new FactModule.Input(input.asOf(), rows, 1), empty);
        assertEquals(1d, r.metrics().get("判定标签准确率"));
        assertFalse(r.passed());
    }

    @Test
    void productionScoringDetectsAllSeededDefects() {
        var m = new MutationModule();
        assertTrue(m.assess((MutationModule.Input) m.example(), empty).passed());
    }
}
