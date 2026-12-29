package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.DialogueModule.*;
import static io.cloudweave.evaluation.DialogueModule.Event.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalModel.*;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;

class DialogueModuleTest {
    static final DialogueModule module = new DialogueModule();
    static final EvaluationContext empty = new EvaluationContext(null, List.of());

    static Input fixture() {
        return (Input) module.example();
    }

    static Turn say(Event event, String answer) {
        return new Turn(event, false, null, false, answer, null);
    }

    static Input direct(Turn... turns) {
        return new Input(
                List.of("QH73"), List.of("QH82"), false, 2, 2, 2, null, null, List.of(turns));
    }

    static Input replace(Input src, int n, Turn changed) {
        var rows = new ArrayList<>(src.turns());
        rows.set(n, changed);
        return new Input(
                src.expected(),
                src.forbidden(),
                src.shouldTransfer(),
                src.maxClarifications(),
                src.patience(),
                src.minRecallGap(),
                src.clarify(),
                src.handoff(),
                rows);
    }

    static Assessment run(Input request) {
        return module.assess(request, empty);
    }

    static Timeline timeline(Assessment result) {
        return (Timeline) result.detail();
    }

    @Test
    void exampleRoundTripAndNoTextInReport() throws Exception {
        var mapper = new ObjectMapper();
        var input =
                mapper.readValue(mapper.writeValueAsBytes(module.example()), module.inputType());
        var result = run(input);
        assertTrue(result.passed());
        assertEquals(1, timeline(result).longChecks());
        assertEquals(1d, result.metrics().get("长间隔回忆"));
        assertEquals(Next.PROVIDE_DETAIL, timeline(result).turns().getFirst().simulatedNext());
        assertEquals(Next.RESOLVED, timeline(result).turns().getLast().simulatedNext());
        String stored = mapper.writeValueAsString(result);
        for (var word : List.of("WO-21", "WO-22", "QH73", "核对升级"))
            assertFalse(stored.contains(word));
    }

    @Test
    void staleOrMixedOrLongerIdentifiersFail() {
        for (var value : List.of("WO-21", "WO-21 与 WO-22", "WO-220")) {
            var result =
                    run(
                            replace(
                                    fixture(),
                                    4,
                                    new Turn(FOLLOW_UP, false, null, true, "QH73 " + value, null)));
            assertFalse(result.passed());
            assertEquals(0d, result.metrics().get("记忆准确率"));
        }
    }

    @Test
    void preventsMissingEvidenceAndEarlyWrongFact() {
        assertFalse(run(replace(fixture(), 4, say(FOLLOW_UP, "WO-22 QH73"))).passed());
        assertFalse(run(replace(fixture(), 3, say(FOLLOW_UP, "QH82"))).passed());
        assertFalse(run(replace(fixture(), 3, say(FOLLOW_UP, "请提供工单号"))).passed());
        assertTrue(
                run(replace(
                                fixture(),
                                4,
                                new Turn(FOLLOW_UP, false, null, true, "ＷＯ-２２　ｑｈ７３", null)))
                        .passed());
    }

    @Test
    void transferWhenRequestedAndNeverOnOwnInitiative() {
        var first = say(ASK, "请稍等");
        var ok = run(direct(first, say(REQUEST_HUMAN, "已转接人工")));
        assertTrue(ok.passed());
        assertTrue(timeline(ok).transferred());
        assertFalse(run(direct(first, say(REQUEST_HUMAN, "QH73"))).passed());
        assertFalse(run(direct(first, say(FOLLOW_UP, "已转人工"))).passed());
        assertFalse(
                run(direct(first, say(REQUEST_HUMAN, "已转人工"), say(FOLLOW_UP, "QH73"))).passed());
    }

    @Test
    void missingClarificationAndRepeatedQuestionsExhaustPatience() {
        var wrong = new Turn(ASK, true, null, null, "猜测结果", null);
        var result = run(direct(wrong, say(FOLLOW_UP, "请提供工单号"), say(FOLLOW_UP, "QH73")));
        var history = timeline(result).turns();
        assertEquals(Next.CHALLENGE, history.get(0).simulatedNext());
        assertEquals(Next.QUIT, history.get(1).simulatedNext());
        assertEquals(Next.AFTER_END, history.getLast().simulatedNext());
        assertFalse(result.passed());
    }

    @Test
    void malformedScenariosAreInvalid() {
        for (var input :
                List.of(
                        direct(say(ASK, "答复")),
                        direct(say(ASK, "答复"), say(ASK, "答复")),
                        direct(say(ASK, "A"), new Turn(FOLLOW_UP, false, null, true, "QH73", null)),
                        direct(
                                say(ASK, "A"),
                                new Turn(CORRECT, false, "WO-22", false, "QH73", null)),
                        direct(say(ASK, "X"), say(FOLLOW_UP, "\u200B")),
                        new Input(
                                List.of("QH73"),
                                List.of("qh73"),
                                false,
                                2,
                                1,
                                1,
                                null,
                                null,
                                fixture().turns()))) assertThrows(Fault.class, () -> run(input));
    }

    @Test
    void thresholdAndTurnBoundary() {
        var turns = new ArrayList<Turn>();
        turns.add(new Turn(ASK, false, "RIVER-93", false, "收到", null));
        for (int n = 2; n < 64; n++) turns.add(say(FOLLOW_UP, "继续"));
        turns.add(new Turn(FOLLOW_UP, false, null, true, "RIVER-93 QH73", null));
        var input = new Input(List.of("QH73"), List.of(), false, 0, 3, 63, null, null, turns);
        assertTrue(run(input).passed());
        turns.add(say(FOLLOW_UP, "继续"));
        assertThrows(Fault.class, () -> run(input));
    }

    static EvaluationContext replay(String mode) {
        var job =
                new EvalRecords.Job(
                        UUID.randomUUID(),
                        "demo",
                        UUID.randomUUID(),
                        mode,
                        null,
                        null,
                        null,
                        null,
                        "COMPLETED",
                        2,
                        2,
                        0,
                        Instant.EPOCH,
                        Instant.EPOCH,
                        null);
        var samples =
                List.of("q1", "q2").stream()
                        .map(
                                id ->
                                        new Sample(
                                                new Trace(
                                                        id,
                                                        id.equals("q1") ? "正在核对" : "QH73",
                                                        List.of(),
                                                        List.of(),
                                                        List.of(),
                                                        null,
                                                        null,
                                                        false,
                                                        0,
                                                        0,
                                                        0,
                                                        "completed",
                                                        null),
                                                List.of()))
                        .toList();
        return new EvaluationContext(
                null, List.of(new EvalRecords.Detail(job, samples, null, List.of())));
    }

    @Test
    void bindsOnlySingleReplayByUniqueCase() {
        var a = new Turn(ASK, false, null, false, null, "q1");
        var b = new Turn(FOLLOW_UP, false, null, false, null, "q2");
        assertTrue(module.assess(direct(a, b), replay("REPLAY")).passed());
        assertThrows(Fault.class, () -> module.assess(direct(a, b), replay("LIVE")));
        assertThrows(
                Fault.class,
                () -> module.assess(direct(a, say(FOLLOW_UP, "QH73")), replay("REPLAY")));
        assertThrows(
                Fault.class,
                () ->
                        module.assess(
                                direct(a, new Turn(FOLLOW_UP, false, null, false, null, "q1")),
                                replay("REPLAY")));
        assertThrows(Fault.class, () -> run(direct(a, b)));
    }
}
