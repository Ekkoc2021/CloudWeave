package io.cloudweave.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.AttributionEvidence.*;
import io.cloudweave.evaluation.AttributionProbe.*;
import io.cloudweave.evaluation.EvalModel.*;
import io.cloudweave.evaluation.EvalRecords.*;
import io.cloudweave.identity.Actor;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;

class AttributionProbeTest {
    static final AttributionProbe PROBE = new AttributionProbe();
    static final Input INPUT = PROBE.example();
    static final ObjectMapper JSON = new ObjectMapper();
    private static final Actor ADMIN =
            new Actor("private-project", "private-app", "private-user", true, Set.of(), Set.of());
    private static final Policy POLICY =
            new Policy(.8, 1, .05, 5000, 1_000_000, List.of("execution", "abstention", "task"));
    private static final UUID SUITE = new UUID(7, 11);
    private static final UUID RUN = new UUID(7, 12);

    private static Question question(int pos) {
        return new Question(
                "private-id" + pos,
                "private-request" + pos,
                Map.of("key", "private-credential"),
                List.of("受理中"),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                false,
                "");
    }

    private static Trace trace(int pos) {
        return new Trace(
                question(pos).id(),
                "已完结",
                List.of("private-source"),
                List.of("private-context"),
                List.of("private-tool"),
                List.of("private-skill"),
                List.of("private-memory"),
                false,
                50,
                8,
                100,
                "completed",
                RUN,
                new Observations(
                        List.of(),
                        List.of(
                                new McpStep(
                                        "private-server",
                                        "private-tool",
                                        "private-protocol",
                                        Map.of("x", "private-argument"),
                                        "private-result",
                                        "private-action",
                                        50L))));
    }

    static Sample sample(int pos, Object... fields) {
        Map<String, Double> values = new LinkedHashMap<>();
        for (var key : EvalInputs.BASE) values.put(key, 1d);
        for (int i = 0; i < fields.length; i += 2)
            values.put((String) fields[i], (Double) fields[i + 1]);
        var metrics =
                values.entrySet().stream()
                        .map(e -> new Metric(e.getKey(), e.getValue(), "private-reason"))
                        .toList();
        return new Sample(trace(pos), metrics);
    }

    static EvaluationContext context(List<Sample> samples) {
        return context(samples, POLICY);
    }

    static EvaluationContext context(List<Sample> samples, Policy policy) {
        int n = samples.size();
        List<Question> qs = new ArrayList<>();
        for (int i = 1; i <= n; i++) qs.add(question(i));
        var suite = new Suite(SUITE, "private-suite", "private-name", 1, qs, policy, Instant.EPOCH);
        var job =
                new Job(
                        new UUID(7, 14),
                        "private-job",
                        SUITE,
                        "REPLAY",
                        null,
                        null,
                        null,
                        null,
                        "COMPLETED",
                        n,
                        n,
                        0,
                        Instant.EPOCH,
                        Instant.EPOCH,
                        null);
        var d =
                new Detail(
                        job,
                        samples,
                        EvalReports.summarize(samples, policy),
                        List.of(
                                new Review(
                                        new UUID(7, 16), "REWORK", "private-note", Instant.EPOCH)));
        return new EvaluationContext(ADMIN, List.of(d), Map.of(SUITE, suite), Map.of());
    }

    static ObjectNode item(int number, String key, String layer, double confidence) {
        return JSON.createObjectNode()
                .put("caseNo", number)
                .put("metric", key)
                .put("layer", layer)
                .put("confidence", confidence);
    }

    static ObjectNode reply(ObjectNode... rows) {
        var obj = JSON.createObjectNode();
        for (var row : rows) obj.withArray("items").add(row);
        return obj;
    }

    static Analysis analyze(EvaluationContext ctx, JsonNode response) {
        return (Analysis) PROBE.interpret(INPUT, ctx, response).detail();
    }

    @Test
    void realScorersProduceAnonymousFallbackForWrongStatus() throws Exception {
        var q =
                new Question(
                        "wo-a",
                        "合成工单已收到尚未办结，请用标准状态词回答。",
                        Map.of(),
                        List.of("受理中"),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        false,
                        "");
        var t =
                new Trace(
                        q.id(),
                        "已完结",
                        List.of(),
                        List.of(),
                        List.of(),
                        null,
                        null,
                        false,
                        50,
                        8,
                        100,
                        "completed",
                        null);
        var sample = new Sample(t, new EvalEngine().evaluate(q, t));
        var base = context(List.of(sample));
        var suite = new Suite(SUITE, "status", "status", 1, List.of(q), POLICY, Instant.EPOCH);
        var ctx = new EvaluationContext(ADMIN, base.jobs(), Map.of(SUITE, suite), Map.of());
        var packet = PROBE.prepare(INPUT, ctx);
        assertEquals(
                List.of("expected", "task"),
                packet.cases().getFirst().low().stream().map(Signal::metric).toList());
        var analysis = analyze(ctx, reply(item(1, "task", "REVIEW", .61)));
        assertEquals("RULE_MODEL_REVIEW", analysis.actions().getFirst().source());
        assertTrue(analysis.actions().getFirst().manualReasons().size() >= 2);
        var serialized = JSON.writeValueAsString(List.of(packet, analysis));
        for (var s : List.of("wo-a", "已完结", "受理中", "合成工单", "private-"))
            assertFalse(serialized.contains(s));
    }

    @Test
    void noRawFieldsOrUnregisteredPropertiesReachModelOrReport() throws Exception {
        var ctx = context(List.of(sample(1, "mcpArguments", .44, "private-metric", 0d)));
        String before = ctx.jobs().toString();
        var packet = PROBE.prepare(INPUT, ctx);
        var res = PROBE.interpret(INPUT, ctx, reply(item(1, "mcpArguments", "TOOL", .8)));
        var result = (Analysis) res.detail();
        assertTrue(res.passed());
        assertEquals("RULE_MODEL_HYPOTHESIS", result.actions().getFirst().source());
        assertEquals(Layer.REVIEW, result.actions().getFirst().evidence().low().getFirst().rule());
        assertTrue(result.actions().getFirst().retest().contains("0.8"));
        String body = JSON.writeValueAsString(List.of(res, packet));
        for (var s : List.of("private-", "已完结", "受理中", RUN.toString(), SUITE.toString()))
            assertFalse(body.contains(s));
        assertFalse(JSON.writeValueAsString(packet).contains("samplePosition"));
        assertEquals(before, ctx.jobs().toString());
    }

    @Test
    void automaticSelectionOrdersMixedBeforeUnknownBeforeNearAndSkipsClearCases() {
        var ctx =
                context(
                        List.of(
                                sample(1, "recall", 0d),
                                sample(2, "tools", .76),
                                sample(3, "task", 0d),
                                sample(4, "recall", 0d, "tools", 0d),
                                sample(5)));
        var selection = AttributionEvidence.select(ctx, 8);
        assertEquals(List.of(4, 3, 2), selection.positions());
        var result =
                PROBE.interpret(
                        new Input(2, .8),
                        ctx,
                        reply(item(2, "task", "REVIEW", 1), item(1, "tools", "TOOL", 1)));
        assertFalse(result.passed());
        var report = (Analysis) result.detail();
        assertEquals(1, report.omitted());
        assertEquals(4, report.actions().getFirst().samplePosition());
        assertTrue(report.actions().getFirst().evidence().flags().contains(Flag.MIXED));
        assertFalse(report.actions().getFirst().manualReasons().isEmpty());
    }

    @Test
    void noBillableCallForClearOrPureMissingEvidence() {
        for (var row :
                List.of(
                        sample(1),
                        sample(1, "tools", 0d),
                        sample(1, "task", null),
                        sample(1, "private-bad", 0d))) {
            var ctx = context(List.of(row));
            assertThrows(Fault.class, () -> PROBE.prepare(INPUT, ctx));
        }
    }

    @Test
    void strongerConfidenceCannotClearAmbiguityOrCriticalGaps() {
        for (var row :
                List.of(
                        sample(1, "faithfulness", .1),
                        sample(1, "judge", 0d),
                        sample(1, "abstention", null, "mcpProtocol", .1),
                        sample(1, "safety", 0d, "task", 0d),
                        sample(
                                1,
                                "tools",
                                .75,
                                "skills",
                                .55,
                                "memory",
                                .2,
                                "expected",
                                .4,
                                "noiseResistance",
                                .2,
                                "mrr",
                                .4,
                                "wcp",
                                .5))) {
            var ctx = context(List.of(row));
            var signal = PROBE.prepare(INPUT, ctx).cases().getFirst().low().getFirst();
            var result =
                    PROBE.interpret(
                            INPUT,
                            ctx,
                            reply(item(1, signal.metric(), signal.choices().getFirst().name(), 1)));
            assertFalse(result.passed());
        }
    }

    @Test
    void preservesNoiseDependentRuleAndRequiresHumanForMissingControl() {
        var ctx =
                context(
                        List.of(
                                sample(1, "faithfulness", .76, "noiseResistance", .4),
                                sample(2, "faithfulness", .76, "noiseResistance", .95),
                                sample(3, "faithfulness", .76)));
        var selected = AttributionEvidence.select(ctx, 8);
        var layers = new HashMap<Integer, Layer>();
        for (var c : selected.packet().cases()) {
            var signal =
                    c.low().stream()
                            .filter(s -> s.metric().equals("faithfulness"))
                            .findFirst()
                            .orElseThrow();
            layers.put(selected.positions().get(c.caseNo() - 1), signal.rule());
        }
        assertEquals(Map.of(1, Layer.RETRIEVAL, 2, Layer.PROMPT, 3, Layer.REVIEW), layers);
    }

    @Test
    void honorsRubricThresholdsAndLowConfidence() {
        var p =
                new Policy(
                        .8,
                        1,
                        .05,
                        5000,
                        1_000_000,
                        List.of("execution", "task", "abstention", "clarity"),
                        new Rubric("private-instruction", "private-role", Map.of("clarity", .95)));
        var ctx = context(List.of(sample(1, "clarity", .91)), p);
        var c = PROBE.prepare(INPUT, ctx).cases().getFirst();
        assertEquals(.95, c.low().getFirst().target());
        assertTrue(c.flags().contains(Flag.NEAR_THRESHOLD));
        assertFalse(
                PROBE.interpret(INPUT, ctx, reply(item(1, "clarity", "PROMPT", .799))).passed());
        assertTrue(PROBE.interpret(INPUT, ctx, reply(item(1, "clarity", "PROMPT", .8))).passed());
    }

    @Test
    void everyReplyMustReferenceItsOwnMeasuredSignal() {
        var ctx = context(List.of(sample(1, "mcpSelection", .2), sample(2, "memoryConflict", .2)));
        var one = item(1, "mcpSelection", "TOOL", .9);
        var two = item(2, "memoryConflict", "MEMORY", .9);
        assertTrue(PROBE.interpret(INPUT, ctx, reply(two, one)).passed());
        for (var response :
                List.of(
                        reply(one),
                        reply(one, one),
                        reply(one, two, one),
                        reply(one, two).put("extra", "x"),
                        reply(one, item(2, "mcpSelection", "TOOL", 1)),
                        reply(one, two.deepCopy().put("metric", "task")),
                        reply(one, two.deepCopy().put("layer", "PROMPT")),
                        reply(one, two.deepCopy().put("caseNo", 3)))) {
            assertThrows(Fault.class, () -> analyze(ctx, response));
        }
    }

    @Test
    void disallowsFreeTextNumericCoercionAndInvalidConfidence() {
        var ctx = context(List.of(sample(1, "task", 0d)));
        var ok = item(1, "task", "REVIEW", .9);
        for (var bad :
                List.of(
                        ok.deepCopy().put("caseNo", 1.0),
                        ok.deepCopy().put("caseNo", "1"),
                        ok.deepCopy().put("metric", 1),
                        ok.deepCopy().put("reason", "private-data"),
                        ok.deepCopy().put("confidence", -.01),
                        ok.deepCopy().put("confidence", 1.001),
                        ok.deepCopy().put("confidence", Double.NaN),
                        ok.deepCopy().put("confidence", "0.8"),
                        ok.deepCopy().putNull("confidence"))) {
            var err = assertThrows(Fault.class, () -> analyze(ctx, reply(bad)));
            assertFalse(err.getMessage().contains("private"));
        }
        assertThrows(Fault.class, () -> analyze(ctx, null));
    }

    @Test
    void validatesBatchScopeAndLimits() {
        var ctx = context(List.of(sample(1, "task", .1)));
        for (var input :
                List.of(
                        new Input(0, .8),
                        new Input(9, .8),
                        new Input(4, .4),
                        new Input(1, Double.NaN)))
            assertThrows(Fault.class, () -> PROBE.prepare(input, ctx));
        var viewer = new Actor("test", "app", "user", false, Set.of(), Set.of());
        var unauthorized = new EvaluationContext(viewer, ctx.jobs(), ctx.suites(), Map.of());
        assertEquals(
                403, assertThrows(Fault.class, () -> PROBE.prepare(INPUT, unauthorized)).status);
        assertThrows(
                Fault.class, () -> PROBE.prepare(INPUT, new EvaluationContext(ADMIN, List.of())));
        assertThrows(
                Fault.class, () -> PROBE.prepare(INPUT, new EvaluationContext(ADMIN, ctx.jobs())));
    }
}
