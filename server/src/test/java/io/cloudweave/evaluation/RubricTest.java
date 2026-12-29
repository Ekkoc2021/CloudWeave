package io.cloudweave.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalInputs.Draft;
import io.cloudweave.evaluation.EvalModel.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class RubricTest {
    private static final List<String> BASE = List.of("execution", "abstention", "task");
    private static final String GOOD =
            """
{"score":5,"reason":"ok","instructionFollowing":5,"roleConsistency":4,"clarity":5,"answerRelevance":5}
""";

    private Policy policy(Map<String, Double> limits) {
        var r = new Rubric("先给结论", "不能承诺办结", limits);
        return new Draft(
                        "review",
                        "v2",
                        0,
                        EvalInputsTest.DEMO,
                        new Policy(.8, .5, .05, 10000, 10000, BASE, r))
                .checked()
                .policy();
    }

    private Sample sample(String id, boolean scored) {
        var t =
                new Trace(
                        id,
                        "ok",
                        List.of(),
                        List.of(),
                        null,
                        null,
                        null,
                        false,
                        1,
                        1,
                        1,
                        "completed",
                        UUID.randomUUID());
        var scores = new ArrayList<Metric>();
        for (String k : BASE) scores.add(new Metric(k, 1d, "ok"));
        if (scored) scores.addAll(GradeMath.scores(GOOD, true));
        return new Sample(t, scores);
    }

    @Test
    void localRulesCannotClaimJudgeEvidence() {
        for (String key : Rubric.AXES) {
            var engine =
                    new EvalEngine(List.of((q, t) -> List.of(new Metric(key, 1d, "untrusted"))));
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            engine.evaluate(
                                    EvalInputsTest.DEMO.getFirst(),
                                    EvalInputsTest.demoReplay(true).getFirst()));
        }
    }

    @Test
    void oldVersionsOmitTheOptionalField() throws Exception {
        var mapper = new ObjectMapper();
        var old = new Policy(.8, 1, .05, 10, 100, BASE);
        var encoded = mapper.writeValueAsString(old);
        assertFalse(encoded.contains("rubric"));
        assertEquals(old, mapper.readValue(encoded, Policy.class));
        assertEquals(4, old.withJudge().requiredMetrics().size());
        assertEquals(
                policy(null),
                mapper.readValue(mapper.writeValueAsString(policy(null)), Policy.class));
    }

    @Test
    void noDowngradeOrMissingFields() {
        assertEquals(5, GradeMath.scores(GOOD, true).size());
        assertThrows(IllegalArgumentException.class, () -> GradeMath.scores(GOOD, false));
        for (String invalid :
                List.of(
                        "{\"score\":5,\"reason\":\"partial\"}",
                        GOOD.replace("clarity", "other"),
                        GOOD.replace(":4", ":0"),
                        GOOD.replace(":4", ":6"),
                        GOOD.replace(":4", ":4.9"),
                        GOOD.replace(":4", ":\"4\""),
                        GOOD.replace(":4", ":4,\"roleConsistency\":4"),
                        GOOD + "{}")) {
            assertThrows(IllegalArgumentException.class, () -> GradeMath.scores(invalid, true));
        }
    }

    @Test
    void axesAreRequiredAndThresholdsOnlyTighten() {
        assertEquals(8, policy(null).requiredMetrics().size());
        assertThrows(Fault.class, () -> policy(Map.of("roleConsistency", .7)));
        assertThrows(Fault.class, () -> policy(Map.of("roleConsistency", 1.1)));
        assertThrows(Fault.class, () -> policy(Map.of("judge", .99)));
        assertThrows(Fault.class, () -> policy(Map.of("clarity", Double.NaN)));
    }

    @Test
    void aPerfectOverallCannotHideRoleDrift() {
        var data = List.of(sample("a", true));
        assertTrue(EvalReports.summarize(data, policy(null)).passed());
        var strict = policy(Map.of("roleConsistency", .95));
        var blocked = EvalReports.summarize(data, strict);
        assertFalse(blocked.passed());
        assertTrue(blocked.alerts().getFirst().contains("roleConsistency"));
        assertEquals(.15, blocked.tasks().getFirst().gap(), 1e-9);
        assertFalse(EvalReports.compare(data, data, strict).passed());
    }

    @Test
    void incompleteJudgmentBlocksEvenWhenCoverageFloorIsLower() {
        var result =
                EvalReports.summarize(List.of(sample("a", true), sample("b", false)), policy(null));
        assertFalse(result.passed());
        assertEquals(5, result.alerts().size());
        assertTrue(result.tasks().stream().allMatch(t -> t.cases().equals(List.of("b"))));
    }
}
