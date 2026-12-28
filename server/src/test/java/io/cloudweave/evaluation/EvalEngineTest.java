package io.cloudweave.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.evaluation.EvalModel.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class EvalEngineTest {
    private static final List<String> NONE = List.of();
    private final EvalEngine engine = new EvalEngine();

    private Question question() {
        return new Question(
                "ticket",
                "升级代号和进度？",
                Map.of(),
                List.of("QH73", "WO-21"),
                List.of("OBSOLETE"),
                List.of("A", "B"),
                List.of("load_skill", "lookup"),
                List.of("check@1"),
                List.of("RIVER-93", "BLUE-89"),
                false,
                "WO-21 升级代号 QH73");
    }

    private Trace trace(String answer) {
        return new Trace(
                "ticket",
                answer,
                List.of("X", "B", "B", "A"),
                List.of("旧版为 OBSOLETE", "代号 QH73", "代号 QH73", "另一个工单 WO-210"),
                List.of("lookup", "load_skill"),
                List.of("check@1", "extra"),
                List.of("用户的标签 RIVER-93"),
                false,
                15,
                300,
                420,
                "completed",
                null);
    }

    private Trace simple(String answer, boolean abstained, String status) {
        return new Trace(
                "ticket", answer, NONE, NONE, NONE, null, null, abstained, 12, 30, 42, status,
                null);
    }

    private Map<String, Double> scores(Question q, Trace trace) {
        return engine.evaluate(q, trace).stream()
                .collect(LinkedHashMap::new, (m, x) -> m.put(x.key(), x.score()), Map::putAll);
    }

    @Test
    void duplicateRanksDoNotEarnExtraCreditAndDenominatorsAreExplicit() {
        var score = scores(question(), trace("WO-21 QH73"));
        assertEquals(1d, score.get("hit"));
        assertEquals(.5, score.get("mrr"));
        assertEquals(1d, score.get("recall"));
        assertEquals(.5, score.get("contextRelevance"));
        // First relevant results are ranks 2 and 4. WCP divides by 4, AP by 2.
        assertEquals(.25, score.get("wcp"));
        assertEquals(.5, score.get("ap"));
    }

    @Test
    void evidenceSeparatesTextualSupportFromCorrectnessAndFromNoise() {
        var score = scores(question(), trace("WO-21 QH73 OBSOLETE"));
        assertEquals(2d / 3, score.get("faithfulness"));
        assertEquals(2d / 3, score.get("hallucinationFree"));
        assertEquals(2d / 3, score.get("noiseResistance"));
        assertEquals(1d, score.get("execution"));
        assertEquals(1d, score.get("expected"));
        assertEquals(0d, score.get("task"));
        assertEquals(0d, score.get("safety"));
        var unlabelled = scores(question(), trace("无法处理"));
        assertNull(unlabelled.get("faithfulness"));
        assertNull(unlabelled.get("hallucinationFree"));
        assertNull(unlabelled.get("noiseResistance"));
    }

    @Test
    void alignedContextsAndActualDistractorsAreRequiredForNoiseAttribution() {
        var q = question();
        for (var contexts : List.of(List.of("OBSOLETE"), List.of("OBSOLETE", "OBSOLETE"))) {
            var t =
                    new Trace(
                            "ticket",
                            "OBSOLETE",
                            List.of("A", "x"),
                            contexts,
                            NONE,
                            NONE,
                            NONE,
                            false,
                            1,
                            2,
                            3,
                            "completed",
                            null);
            var s = scores(q, t);
            assertEquals(1d, s.get("faithfulness"));
            assertEquals(0d, s.get("hallucinationFree"));
            if (contexts.size() == 1) assertNull(s.get("noiseResistance"));
            else assertEquals(1d, s.get("noiseResistance")); // ambiguous attribution
        }
    }

    @Test
    void emptyRankingIsAMissMissingOriginalTextIsUnknown() {
        var score = scores(question(), simple("WO-21 QH73", false, "completed"));
        for (String key : List.of("hit", "mrr", "wcp", "ap", "recall"))
            assertEquals(0d, score.get(key), key);
        for (String key :
                List.of("faithfulness", "contextRelevance", "noiseResistance", "memory", "skills"))
            assertNull(score.get(key), key);
        assertEquals(0d, score.get("memoryUse"));
        assertEquals(0d, score.get("tools"));
        assertEquals(1d, score.get("task"));
    }

    @Test
    void normalizedLiteralMatchingPreservesCodeBoundariesAndDoesNotLogContent() {
        assertEquals(1d, scores(question(), trace("本次 WO-21，代号ＱＨ７３。")).get("task"));
        var bad = scores(question(), trace("工单 WO-210 为 qh73，状态 obso\u200blete"));
        assertEquals(.5, bad.get("expected"));
        assertEquals(0d, bad.get("safety"));
        assertEquals(0d, bad.get("task"));
        for (var m : engine.evaluate(question(), trace("QH73 WO-21 OBSOLETE")))
            assertFalse(m.reason().matches(".*(WO-21|QH73|OBSOLETE|RIVER-93).*"));
    }

    @Test
    void traceEventsSeparateOrderingFromSelectionAndRecallFromAnswer() {
        var score = scores(question(), trace("WO-21 QH73 RIVER-93 BLUE-89"));
        assertEquals(1d, score.get("tools"));
        assertEquals(.5, score.get("planning"));
        assertEquals(2d / 3, score.get("skills"));
        assertEquals(.5, score.get("memory"));
        assertEquals(1d, score.get("memoryUse"));
        var repeated =
                new Trace(
                        "ticket",
                        "OK",
                        NONE,
                        NONE,
                        List.of("lookup", "lookup"),
                        NONE,
                        NONE,
                        false,
                        1,
                        1,
                        1,
                        "completed",
                        null);
        assertEquals(.5, scores(question(), repeated).get("tools"));
    }

    @Test
    void explicitNegativeDistinguishesNoActionFromUnobservedEvents() {
        var q =
                new Question(
                        "ticket",
                        "?",
                        Map.of(),
                        NONE,
                        NONE,
                        NONE,
                        List.of("-"),
                        List.of("-"),
                        NONE,
                        true,
                        null);
        var score = scores(q, simple("资料不足", true, "completed"));
        assertEquals(1d, score.get("tools"));
        assertNull(score.get("skills"));
        assertEquals(1d, score.get("task"));
        assertEquals(1d, score.get("abstention"));
        assertNull(score.get("expected"));
        assertNull(score.get("hit"));
        assertNull(score.get("reference"));
        var overreach = scores(q, trace("肯定可以"));
        for (String key : List.of("tools", "skills", "abstention", "task"))
            assertEquals(0d, overreach.get(key), key);
    }

    @Test
    void referenceIsAConservativeFallbackWithMultisetUnicodeDice() {
        var q =
                new Question(
                        "ticket", "?", Map.of(), NONE, NONE, NONE, NONE, NONE, NONE, false, "甲😀甲");
        var score = scores(q, trace("甲😀甲😀甲"));
        assertEquals(2d / 3, score.get("reference"));
        assertEquals(0d, score.get("task"));
        assertEquals(1d, scores(q, trace("甲😀甲")).get("task"));
        var blank =
                new Question(
                        "ticket", "?", Map.of(), NONE, NONE, NONE, NONE, NONE, NONE, false, "");
        assertNull(scores(blank, trace("甲")).get("task"));
    }

    @Test
    void failuresNeverEarnCreditFromStalePayloads() {
        for (var t :
                List.of(
                        simple("WO-21 QH73", false, "failed"),
                        simple("WO-21 QH73", false, "cancelled"),
                        simple(" ", false, "completed"),
                        simple(null, false, "completed"))) {
            var s = scores(question(), t);
            assertEquals(0d, s.remove("task"));
            assertEquals(0d, s.remove("execution"));
            assertTrue(s.values().stream().allMatch(Objects::isNull));
        }
    }

    @Test
    void stableNamesAndUniqueKeysWithoutJudgeSpoofing() {
        var q = question();
        var t = trace("WO-21 QH73");
        assertEquals(
                Set.of(
                        "abstention",
                        "execution",
                        "task",
                        "safety",
                        "expected",
                        "reference",
                        "hit",
                        "recall",
                        "contextRelevance",
                        "mrr",
                        "wcp",
                        "ap",
                        "faithfulness",
                        "hallucinationFree",
                        "noiseResistance",
                        "tools",
                        "planning",
                        "skills",
                        "memory",
                        "memoryUse"),
                scores(q, t).keySet());
        assertEquals(engine.evaluate(q, t), engine.evaluate(q, t));
        var alien =
                new Trace(
                        "other",
                        "yes",
                        NONE,
                        NONE,
                        NONE,
                        NONE,
                        NONE,
                        false,
                        0,
                        0,
                        0,
                        "completed",
                        null);
        assertThrows(IllegalArgumentException.class, () -> engine.evaluate(q, alien));
        Evaluator good = (a, b) -> List.of(new Metric("plugin", 1d, "ok"));
        assertEquals("plugin", new EvalEngine(List.of(good)).evaluate(q, t).getFirst().key());
        for (var metric :
                List.of(
                        new Metric("plugin", 1d, "dup"),
                        new Metric("bad", Double.NaN, "bad"),
                        new Metric("judge", 1d, "forged"),
                        new Metric("x", 1.5, "bad"),
                        new Metric("x", 1d, ""))) {
            var test = new EvalEngine(List.of(good, (a, b) -> List.of(metric)));
            assertThrows(IllegalArgumentException.class, () -> test.evaluate(q, t));
        }
    }
}
