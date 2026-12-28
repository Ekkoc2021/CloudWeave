package io.cloudweave.skill;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.common.Fault;

import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

class LearningTest {
    @Test
    void repeatedNotesOnly() {
        String text = "说明：核对工单\n说明：核对工单\n1. 核对\n1. 核对\n不得写入\n不得写入\n```\n说明：保留\n说明：保留\n```";
        var result = SkillCompactor.apply(text);
        assertEquals(text.substring(text.indexOf('\n') + 1), result.text());
        assertTrue(result.original() > result.retained());
        assertEquals(result.text(), SkillCompactor.apply(result.text()).text());
    }

    @Test
    void learnedSkillIsBoundAndKeepsOrder() {
        var p = Experience.derive("billing", List.of("check", "view"));
        assertEquals(List.of("billing"), p.agents());
        assertTrue(p.instructions().contains("check → view"));
        assertThrows(Fault.class, () -> Experience.derive("billing", List.of("check", "check")));
    }

    @Test
    void concurrentMetadataIsBatchedAndPartitioned() throws Exception {
        var cache = new CandidateVectors();
        var calls = new AtomicInteger();
        var gate = new CountDownLatch(1);
        var space = new CandidateVectors.Namespace("one", "v@1", null);
        var texts = List.of("a", "b", "b", "c");
        java.util.function.Function<List<String>, List<float[]>> load =
                items -> {
                    calls.incrementAndGet();
                    return items.stream().map(s -> new float[] {s.charAt(0), 1}).toList();
                };
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Map<String, float[]>>> futures = new ArrayList<>();
            for (int i = 0; i < 24; i++)
                futures.add(
                        pool.submit(
                                () -> {
                                    gate.await();
                                    return cache.get(space, texts, 2, load);
                                }));
            gate.countDown();
            for (var f : futures) assertEquals(99f, f.get(5, TimeUnit.SECONDS).get("c")[0]);
        }
        assertEquals(2, calls.get());
        cache.get(new CandidateVectors.Namespace("two", "v@1", null), texts, 3, load);
        cache.get(new CandidateVectors.Namespace("one", "v@2", null), texts, 3, load);
        assertEquals(4, calls.get());
    }

    @Test
    void invalidVectorsAreNeverCached() {
        var cache = new CandidateVectors();
        var space = new CandidateVectors.Namespace("one", "v@1", null);
        var input = List.of("a");
        assertThrows(
                Fault.class, () -> cache.get(space, input, 1, x -> List.of(new float[] {0, 0})));
        assertEquals(1, cache.get(space, input, 1, x -> List.of(new float[] {1})).size());
    }
}
