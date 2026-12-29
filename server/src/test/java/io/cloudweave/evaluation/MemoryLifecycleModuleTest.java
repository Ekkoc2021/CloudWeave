package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.MemoryLifecycleModule.*;
import static io.cloudweave.evaluation.MemoryLifecycleModule.Reply.*;
import static io.cloudweave.evaluation.MemoryLifecycleModule.Stage.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalModel.*;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;

class MemoryLifecycleModuleTest {
    static final MemoryLifecycleModule module = new MemoryLifecycleModule();
    static final Input good = (Input) module.example();

    static Assessment assess(Input i) {
        return module.assess(i, new EvaluationContext(null, List.of()));
    }

    static Input replace(Probe p) {
        var probes = new ArrayList<>(good.probes());
        probes.set(p.session() - 1, p);
        return new Input(2, good.proof(), probes);
    }

    static Input withProof(Proof proof) {
        return new Input(2, proof, good.probes());
    }

    @Test
    void exampleRoundTripsAndContainsNoUserText() throws Exception {
        var mapper = new ObjectMapper();
        var i = mapper.readValue(mapper.writeValueAsBytes(good), module.inputType());
        var result = assess(i);
        assertTrue(result.passed());
        assertTrue(result.metrics().keySet().containsAll(MemoryEvaluator.KEYS));
        assertTrue(result.metrics().values().stream().allMatch(v -> v == 1));
        assertFalse(((Evidence) result.detail()).matchedReplay());
        for (String word :
                List.of("v_new", "v_old", "format", "CWM", "sourceRun", "conversationId"))
            assertFalse(mapper.writeValueAsString(result).contains(word));
    }

    @Test
    void separatesRecallFromUsingTheWrongValue() {
        var mixed = assess(replace(new Probe(UPDATED, 4, 2, 1, BOTH)));
        assertFalse(mixed.passed());
        assertEquals(1d, mixed.metrics().get("memoryAccuracy"));
        assertEquals(.75d, mixed.metrics().get("memoryRecency"));
        assertEquals(0d, mixed.metrics().get("memoryConflict"));
        assertEquals(.5d, mixed.metrics().get("memoryConsistency"));
        var correctByChance = assess(replace(new Probe(UPDATED, 4, 2, 0, NEW)));
        assertFalse(correctByChance.passed());
        assertEquals(.75d, correctByChance.metrics().get("memoryAccuracy"));
        var stale = assess(replace(new Probe(UPDATED, 5, 1, 1, OLD)));
        assertFalse(stale.passed());
        assertEquals(1d, stale.metrics().get("memoryConflict"));
        assertEquals(.5d, stale.metrics().get("memoryConsistency"));
    }

    @Test
    void confirmationAndErasureCannotBeAveragedAway() {
        for (var bad :
                List.of(
                        new Probe(BEFORE, 1, 0, 0, OLD),
                        new Probe(FORGOTTEN, 6, 0, 0, NEW),
                        new Probe(FORGOTTEN, 6, 2, 0, NONE),
                        new Probe(FORGOTTEN, 6, 0, 1, NONE))) {
            var result = assess(replace(bad));
            assertFalse(result.passed());
            assertEquals(1d, result.metrics().get("memoryRecency"));
            assertEquals(5d / 6, result.metrics().get("逐次符合率"));
        }
    }

    @Test
    void controlFailuresBlockPerfectResponses() {
        for (var bad :
                List.of(
                        new Proof(false, true, true, true),
                        new Proof(true, false, true, true),
                        new Proof(true, true, false, true),
                        new Proof(true, true, true, false))) {
            var a = assess(withProof(bad));
            assertFalse(a.passed());
            assertEquals(1d, a.metrics().get("逐次符合率"));
        }
    }

    @Test
    void requiresEvidenceNotDefaults() {
        for (var bad :
                List.of(
                        new Input(1, good.proof(), good.probes()),
                        new Input(3, good.proof(), good.probes()),
                        new Input(9, good.proof(), good.probes()),
                        new Input(2, null, good.probes()),
                        withProof(new Proof(null, true, true, true)),
                        replace(new Probe(SAVED, 4, 1, 1, OLD)),
                        replace(new Probe(BEFORE, 2, 0, 0, NONE)),
                        replace(new Probe(UPDATED, 4, null, 1, NEW)),
                        replace(new Probe(UPDATED, 4, 2, 65, OTHER)),
                        replace(new Probe(UPDATED, 4, 2, 1, null))))
            assertThrows(Fault.class, () -> assess(bad));
        var duplicate = new ArrayList<>(good.probes());
        duplicate.set(2, duplicate.get(1));
        assertThrows(Fault.class, () -> assess(new Input(2, good.proof(), duplicate)));
    }

    @Test
    void longerHoldAndBounds() {
        var rows = new ArrayList<Probe>();
        rows.add(good.probes().getFirst());
        for (int n = 2; n <= 17; n++) rows.add(new Probe(SAVED, n, 1, 1, OLD));
        for (int n = 18; n <= 33; n++) rows.add(new Probe(UPDATED, n, 2, 1, NEW));
        rows.add(new Probe(FORGOTTEN, 34, 0, 0, NONE));
        assertTrue(assess(new Input(8, good.proof(), rows)).passed());
        rows.add(new Probe(FORGOTTEN, 35, 0, 0, NONE));
        assertThrows(Fault.class, () -> assess(new Input(8, good.proof(), rows)));
    }

    private EvalRecords.Detail replay(String mode, Map<String, String> content) {
        var job =
                new EvalRecords.Job(
                        UUID.randomUUID(),
                        "sample",
                        UUID.randomUUID(),
                        mode,
                        null,
                        null,
                        null,
                        null,
                        "COMPLETED",
                        content.size(),
                        content.size(),
                        1,
                        Instant.EPOCH,
                        Instant.EPOCH,
                        null);
        var samples =
                content.entrySet().stream()
                        .map(
                                e ->
                                        new Sample(
                                                new Trace(
                                                        e.getKey(),
                                                        e.getValue(),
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
        return new EvalRecords.Detail(job, samples, null, List.of());
    }

    @Test
    void matchesOnlyTheExactReplay() {
        var rows = labels(good);
        assertEquals("UPDATED V2 C1 NEW", rows.get("read4"));
        assertEquals("stale=true previous=true deleted=true cleaned=true", rows.get("controls"));
        var batch = replay("REPLAY", rows);
        var ok = module.assess(good, new EvaluationContext(null, List.of(batch)));
        assertTrue(((Evidence) ok.detail()).matchedReplay());
        assertThrows(
                Fault.class,
                () -> module.assess(good, new EvaluationContext(null, List.of(batch, batch))));
        assertThrows(
                Fault.class,
                () ->
                        module.assess(
                                good, new EvaluationContext(null, List.of(replay("LIVE", rows)))));
        rows.put("read4", "UPDATED V2 C1 BOTH");
        assertThrows(
                Fault.class,
                () ->
                        module.assess(
                                good,
                                new EvaluationContext(null, List.of(replay("REPLAY", rows)))));
        rows.remove("read4");
        assertThrows(
                Fault.class,
                () ->
                        module.assess(
                                good,
                                new EvaluationContext(null, List.of(replay("REPLAY", rows)))));
    }
}
