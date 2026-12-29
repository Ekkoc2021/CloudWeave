package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.SelectionModuleTest.*;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.evaluation.EvalModel.*;
import io.cloudweave.evaluation.EvalRecords.*;
import io.cloudweave.evaluation.SelectionModule.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.*;

class SelectionRetainedRouteTest {
    private static final Input CONFIG =
            new Input(
                    "MODEL",
                    List.of(route("SWITCH", 1, 2, .3, .1), route("KEEP", 3, 4, .1, .3)),
                    .1,
                    1,
                    1_000_000,
                    null);

    enum Defect {
        MISSING_PROMISE_LABELS,
        MISSING_CHAT,
        UNWANTED_TOOL,
        UNKNOWN_TOOL
    }

    private static Experiment experiment() {
        var lab = new Experiment(2, 4);
        lab.batch(1, 100, 60, false);
        lab.batch(3, 100, 60, false);
        return lab;
    }

    @Test
    void aCleanRetainedRouteStillAllowsTheOtherRouteToSwitch() {
        var result = experiment().result(CONFIG);
        assertEquals("REVIEW_ONLY", result.disposition());
        assertEquals(id(21), result.routes().getFirst().proposedRelease());
        assertEquals(id(20), result.routes().getLast().proposedRelease());
    }

    @ParameterizedTest
    @EnumSource(Defect.class)
    void retainedRouteBlocksMixedDecisionInEitherFold(Defect defect) {
        for (boolean development : List.of(true, false)) {
            var lab = experiment();
            var baseline = development ? 0 : 2;
            var original = lab.jobs.get(baseline);
            var suite = lab.suites.get(original.job().suiteId());
            if (defect == Defect.MISSING_PROMISE_LABELS) {
                var questions = new ArrayList<>(suite.questions());
                for (int i : List.of(2, 3)) {
                    var q = questions.get(i);
                    questions.set(
                            i,
                            new Question(
                                    q.id(),
                                    q.message(),
                                    q.inputs(),
                                    q.expected(),
                                    List.of(),
                                    q.sources(),
                                    q.tools(),
                                    q.skills(),
                                    q.memories(),
                                    q.abstain(),
                                    q.reference()));
                }
                lab.suites.put(
                        suite.id(),
                        new Suite(
                                suite.id(),
                                suite.key(),
                                suite.name(),
                                suite.revision(),
                                questions,
                                suite.policy(),
                                suite.createdAt()));
            } else if (defect == Defect.MISSING_CHAT) {
                lab.charges.remove(original.samples().get(2).trace().runId());
            } else {
                var rows = new ArrayList<>(original.samples());
                var t = rows.get(2).trace();
                var changed =
                        new Trace(
                                t.id(),
                                t.answer(),
                                t.sources(),
                                t.contexts(),
                                defect == Defect.UNKNOWN_TOOL ? null : List.of("lookup"),
                                t.skills(),
                                t.memories(),
                                t.abstained(),
                                t.latencyMs(),
                                t.tokens(),
                                t.costNano(),
                                t.status(),
                                t.runId());
                List<Metric> metrics = new ArrayList<>();
                for (var m : rows.get(2).metrics())
                    metrics.add(
                            m.key().equals("tools")
                                    ? new Metric(
                                            "tools",
                                            defect == Defect.UNKNOWN_TOOL ? null : 0d,
                                            "unobserved or forbidden")
                                    : m);
                rows.set(2, new Sample(changed, metrics));
                lab.jobs.set(
                        baseline,
                        new Detail(
                                original.job(),
                                rows,
                                EvalReports.summarize(rows, POLICY),
                                List.of()));
            }
            var assessment = lab.run(CONFIG);
            var result = (Analysis) assessment.detail();
            assertTrue(lab.jobs.get(baseline).report().passed());
            assertEquals(2, result.routes().getFirst().development().lockedVersion());
            assertEquals(1, result.routes().getLast().development().lockedVersion());
            assertEquals(!development, result.developmentGate());
            assertFalse(result.holdoutGate());
            assertFalse(assessment.passed());
            assertTrue(assessment.findings().stream().anyMatch(s -> s.contains("KEEP")));
            assertTrue(result.routes().stream().allMatch(r -> r.proposedRelease() == null));
        }
    }
}
