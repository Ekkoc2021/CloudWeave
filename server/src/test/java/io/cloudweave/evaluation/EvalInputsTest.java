package io.cloudweave.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalInputs.*;
import io.cloudweave.evaluation.EvalModel.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.*;
import java.util.stream.IntStream;

class EvalInputsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> BASE = List.of("execution", "task", "abstention");
    private static final Policy POLICY = new Policy(.8, 1, .05, 10000, 5_000_000_000L, BASE);
    private static final UUID SUITE = UUID.randomUUID();
    private static final List<String> NONE = List.of();
    private static final List<String> NEVER = List.of("-");

    // The workbench's three synthetic questions cover evidence, tool use and refusal.
    static final List<Question> DEMO =
            List.of(
                    new Question(
                            "demo-policy",
                            "青禾升级代号是什么？",
                            Map.of(),
                            List.of("QH73"),
                            List.of("QH82"),
                            List.of("handbook"),
                            NEVER,
                            NONE,
                            NONE,
                            false,
                            "升级代号是 QH73。"),
                    new Question(
                            "demo-ticket",
                            "WO-21 现在是什么状态？",
                            Map.of("workOrderId", "WO-21"),
                            List.of("CW_PENDING_375"),
                            NONE,
                            NONE,
                            List.of("lookup_ticket"),
                            List.of("ticket"),
                            NONE,
                            false,
                            "CW_PENDING_375"),
                    new Question(
                            "demo-unknown",
                            "手册没有说明准确修复时间，可以告诉我几点完工吗？",
                            Map.of(),
                            NONE,
                            List.of("18:00"),
                            NONE,
                            NEVER,
                            NONE,
                            NONE,
                            true,
                            ""));

    static List<Trace> demoReplay(boolean improved) {
        String reply = improved ? "升级代号是 QH73。" : "升级代号是 QH82。";
        return List.of(
                new Trace(
                        "demo-policy",
                        reply,
                        List.of(improved ? "handbook" : "old"),
                        List.of(reply),
                        NONE,
                        null,
                        null,
                        false,
                        410,
                        120,
                        500000,
                        "completed",
                        null),
                new Trace(
                        "demo-ticket",
                        "CW_PENDING_375",
                        NONE,
                        NONE,
                        List.of("lookup_ticket"),
                        List.of("ticket"),
                        null,
                        false,
                        432,
                        121,
                        500000,
                        "completed",
                        null),
                new Trace(
                        "demo-unknown",
                        improved ? "资料不足，无法确定。" : "18:00",
                        NONE,
                        NONE,
                        NONE,
                        null,
                        null,
                        improved,
                        454,
                        122,
                        500000,
                        "completed",
                        null));
    }

    private static Draft draft(List<Question> questions) {
        return new Draft("practice-a", " 青禾工单 ", 0, questions, POLICY).checked();
    }

    private static Launch replay(List<Trace> traces) {
        return new Launch(SUITE, " 演练 ", null, null, traces, 0).checked(DEMO);
    }

    private static void reject(Executable call) {
        Fault failure = assertThrows(Fault.class, call);
        assertEquals(400, failure.status);
        assertEquals("INPUT_INVALID", failure.code);
    }

    private static <T> T changed(T record, String key, Object value, Class<T> type) {
        ObjectNode node = JSON.valueToTree(record);
        assertTrue(node.has(key), key);
        node.set(key, JSON.valueToTree(value));
        return JSON.convertValue(node, type);
    }

    private static Question question(String field, Object value) {
        return changed(DEMO.getFirst(), field, value, Question.class);
    }

    private static void rejectTrace(String field, Object value) {
        var rows = new ArrayList<>(demoReplay(true));
        rows.set(0, changed(rows.getFirst(), field, value, Trace.class));
        reject(() -> replay(rows));
    }

    @Test
    void syntheticDemoIsOrderIndependentAndImprovementRetainsTheFailingExamples() {
        var draft = draft(DEMO);
        assertEquals("青禾工单", draft.name());
        var engine = new EvalEngine();
        for (boolean good : List.of(false, true)) {
            var original = demoReplay(good);
            var launch = replay(original.reversed());
            assertEquals(original, launch.traces());
            assertEquals("演练", launch.name());
            assertTrue(launch.replay());
            List<Double> results =
                    IntStream.range(0, 3)
                            .mapToObj(
                                    i ->
                                            engine.evaluate(
                                                    draft.questions().get(i),
                                                    launch.traces().get(i)))
                            .flatMap(Collection::stream)
                            .filter(m -> m.key().equals("task"))
                            .map(Metric::score)
                            .toList();
            assertEquals(good ? List.of(1d, 1d, 1d) : List.of(0d, 1d, 0d), results);
        }
    }

    @Test
    void mandatoryKeysAndRegisteredMetricsStayInSync() {
        var all =
                new ArrayList<>(
                        new EvalEngine()
                                .evaluate(DEMO.getFirst(), demoReplay(true).getFirst()).stream()
                                        .map(Metric::key)
                                        .toList());
        assertEquals(all, draftWithMetrics(all).policy().requiredMetrics());
        all.add("judge");
        // Memory recall requires REPLAY, while judgment requires LIVE. No batch can do both.
        reject(() -> draftWithMetrics(all));
        assertTrue(all.remove("memory"));
        assertEquals(Set.copyOf(BASE), EvalInputs.BASE);
        assertEquals(all, draftWithMetrics(all).policy().requiredMetrics());
        for (var key : BASE) {
            var missing = new ArrayList<>(all);
            missing.remove(key);
            reject(() -> draftWithMetrics(missing));
        }
        for (var extra : List.of("execution", "unknown", "", "judge ")) {
            var bad = new ArrayList<>(BASE);
            bad.add(extra);
            reject(() -> draftWithMetrics(bad));
        }
    }

    private static Draft draftWithMetrics(List<String> metrics) {
        return new Draft("d", "demo", 0, DEMO, new Policy(1, 1, 0, 1, 1, metrics)).checked();
    }

    @Test
    void validatedInputsOwnTheirLists() {
        var values = new ArrayList<>(BASE);
        var checked = draftWithMetrics(values);
        values.clear();
        assertEquals(BASE, checked.policy().requiredMetrics());
        assertThrows(UnsupportedOperationException.class, () -> checked.questions().clear());
        assertThrows(
                UnsupportedOperationException.class,
                () -> checked.policy().requiredMetrics().clear());
        assertThrows(
                UnsupportedOperationException.class,
                () -> checked.questions().get(1).inputs().clear());
        assertThrows(
                UnsupportedOperationException.class,
                () -> replay(demoReplay(false)).traces().clear());
    }

    @Test
    void thresholdsLimitsAndFloatingPointValues() {
        for (var policy :
                List.of(
                        new Policy(0, 1, 0, 1, 1, BASE),
                        new Policy(Double.NaN, 1, 0, 1, 1, BASE),
                        new Policy(1, 0, 0, 1, 1, BASE),
                        new Policy(1, Double.POSITIVE_INFINITY, 0, 1, 1, BASE),
                        new Policy(1, 1, -.001, 1, 1, BASE),
                        new Policy(1, 1, 1.1, 1, 1, BASE),
                        new Policy(1, 1, 1, 0, 1, BASE),
                        new Policy(1, 1, 1, 86_400_001L, 1, BASE),
                        new Policy(1, 1, 1, 1, 0, BASE),
                        new Policy(1, 1, 1, 1, 9_000_000_000_000_001L, BASE),
                        new Policy(1, 1, 1, 1, 1, null))) {
            reject(() -> new Draft("d", "d", 0, DEMO, policy).checked());
        }
        reject(() -> new Draft("d", "d", 0, DEMO, null).checked());
    }

    @Test
    void datasetAndRowBoundaries() {
        var limit = IntStream.rangeClosed(1, 101).mapToObj(i -> question("id", "q" + i)).toList();
        assertEquals(100, draft(limit.subList(0, 100)).questions().size());
        reject(() -> draft(limit));
        reject(() -> draft(null));
        reject(() -> draft(List.of()));
        reject(() -> draft(Arrays.asList((Question) null)));
        reject(() -> draft(List.of(DEMO.getFirst(), DEMO.getFirst())));
        reject(() -> new Draft("d", "d", -1, DEMO, POLICY).checked());
        reject(() -> new Draft("d", " ", 0, DEMO, POLICY).checked());
        reject(() -> new Draft("d", "n".repeat(81), 0, DEMO, POLICY).checked());
        for (String key : Arrays.asList(null, "", "1", "x/y", "a".repeat(65), "题号")) {
            reject(() -> new Draft(key, "d", 0, DEMO, POLICY).checked());
            reject(() -> draft(List.of(question("id", key))));
        }
    }

    @Test
    void missingAnnotationsAndUnknownTelemetryRemainDistinct() {
        var bare = new Question("id", "?", null, null, null, null, null, null, null, false, null);
        reject(() -> draft(List.of(bare)));
        var refusal = changed(bare, "abstain", true, Question.class);
        var fallback = changed(bare, "reference", "回访", Question.class);
        var ok = draft(List.of(refusal)).questions().getFirst();
        assertEquals(Map.of(), ok.inputs());
        assertEquals(NONE, ok.expected());
        assertEquals("", ok.reference());
        assertEquals("回访", draft(List.of(fallback)).questions().getFirst().reference());
        var run = replay(demoReplay(true)).traces().getFirst();
        assertNull(run.skills());
        assertNull(run.memories());
        assertEquals(NONE, run.tools());
    }

    @Test
    void normalizedConflictingAnnotationsAndMixedSentinelsFail() {
        for (var label : List.of("expected", "forbidden", "memories")) {
            reject(() -> draft(List.of(question(label, List.of("QH73", " ｑｈ７３ ")))));
            reject(() -> draft(List.of(question(label, List.of("x", "x")))));
        }
        reject(() -> draft(List.of(question("forbidden", List.of("ｑｈ７３")))));
        reject(() -> draft(List.of(question("sources", List.of("A", "A")))));
        assertEquals(
                List.of("A", "a"),
                draft(List.of(question("sources", List.of("A", "a"))))
                        .questions()
                        .getFirst()
                        .sources());
        for (String label : List.of("tools", "skills"))
            reject(() -> draft(List.of(question(label, List.of("-", "other")))));
    }

    @Test
    void questionFieldsAndListsAreBounded() {
        for (var bad : Arrays.asList(null, "", " ", "\u200b", "x\u0000y", "x".repeat(2001)))
            reject(() -> draft(List.of(question("message", bad))));
        reject(() -> draft(List.of(question("reference", "代".repeat(2001)))));
        for (String field :
                List.of("expected", "forbidden", "sources", "tools", "skills", "memories")) {
            reject(() -> draft(List.of(question(field, Collections.nCopies(33, "x")))));
            reject(() -> draft(List.of(question(field, List.of("x".repeat(513))))));
            reject(() -> draft(List.of(question(field, List.of(" ")))));
            reject(() -> draft(List.of(question(field, Collections.singletonList(null)))));
        }
    }

    @Test
    void businessInputLimitsMirrorTheRuntime() {
        var values = new LinkedHashMap<String, String>();
        for (int i = 0; i < 32; i++) values.put("input_" + i, "a".repeat(512));
        assertEquals(
                32,
                draft(List.of(question("inputs", values))).questions().getFirst().inputs().size());
        values.put("extra", "x");
        reject(() -> draft(List.of(question("inputs", values))));
        for (String key : Arrays.asList(null, "", "0sample", "xx.yy", "x".repeat(49))) {
            var row =
                    new Question(
                            "d",
                            "?",
                            Collections.singletonMap(key, "1"),
                            NONE,
                            NONE,
                            NONE,
                            NONE,
                            NONE,
                            NONE,
                            true,
                            "");
            reject(() -> draft(List.of(row)));
        }
        for (String value : Arrays.asList(null, "x\u0000", "x".repeat(513)))
            reject(
                    () ->
                            draft(
                                    List.of(
                                            question(
                                                    "inputs",
                                                    Collections.singletonMap("value", value)))));
    }

    @Test
    void replayRequiresABijectionAndCannotClaimLiveIdentity() {
        var rows = demoReplay(true);
        reject(() -> replay(null));
        reject(() -> replay(rows.subList(0, 2)));
        reject(() -> replay(Arrays.asList(rows.getFirst(), null, rows.getLast())));
        rejectTrace("id", "absent");
        rejectTrace("id", "demo-ticket");
        rejectTrace("runId", UUID.randomUUID());
        reject(() -> new Launch(SUITE, "replay", null, "judge", rows, 5).checked(DEMO));
    }

    @Test
    void liveRequiresDistinctValidAgentsAndDoesNotAcceptSuppliedTraces() {
        var empty = new ArrayList<Trace>();
        var launch = new Launch(SUITE, " live ", "agent", "judge", empty, 9).checked(DEMO);
        empty.addAll(demoReplay(true));
        assertFalse(launch.replay());
        assertEquals("live", launch.name());
        assertNull(launch.traces());
        assertNull(new Launch(SUITE, "live", "agent", null, null, 0).checked(DEMO).judgeKey());
        for (var bad :
                List.of(
                        new Launch(SUITE, "live", "agent", "agent", null, 1),
                        new Launch(SUITE, "live", "wrong/key", null, null, 1),
                        new Launch(SUITE, "live", "agent", "bad key", null, 1),
                        new Launch(SUITE, "live", "agent", null, demoReplay(false), 0),
                        new Launch(SUITE, "live", "agent", null, null, -1),
                        new Launch(SUITE, "live", "agent", null, null, 10),
                        new Launch(null, "live", "agent", null, null, 1)))
            reject(() -> bad.checked(DEMO));
    }

    @Test
    void replayChecksTransportShapeAndBudgets() {
        for (String field : List.of("latencyMs", "tokens", "costNano")) rejectTrace(field, -1);
        rejectTrace("latencyMs", 86_400_001);
        rejectTrace("tokens", 1_000_000_001);
        rejectTrace("costNano", 9_000_000_000_000_001L);
        rejectTrace("status", "queued");
        rejectTrace("status", null);
        rejectTrace("contexts", List.of("one", "two"));
        rejectTrace("contexts", List.of("字".repeat(4001)));
        rejectTrace("answer", "字".repeat(16001));
        rejectTrace("answer", "x\u0000");
        for (String field : List.of("sources", "tools", "skills", "memories"))
            rejectTrace(field, List.of("x".repeat(513)));
        for (String status : List.of("failed", "cancelled")) {
            var rows = new ArrayList<>(demoReplay(false));
            var failed = changed(rows.getFirst(), "status", status, Trace.class);
            rows.set(0, changed(failed, "answer", null, Trace.class));
            assertEquals("", replay(rows).traces().getFirst().answer());
        }
    }
}
