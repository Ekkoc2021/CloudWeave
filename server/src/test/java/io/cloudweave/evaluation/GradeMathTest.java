package io.cloudweave.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class GradeMathTest {
    @Test
    void strictBoundedJudgeUsesTheOneToFiveRubric() {
        for (int i = 1; i <= 5; i++) {
            var grade = EvalEngine.judge("{\"score\":" + i + ",\"reason\":\" 回答切题 \"}");
            assertEquals("judge", grade.key());
            assertEquals(i / 5d, grade.score());
            assertEquals("回答切题", grade.reason());
        }
    }

    @Test
    void malformedOutputAndFabricatedMetadataFailWithoutEchoingInput() {
        var good = "{\"score\":5,\"reason\":\"private\"}";
        var invalid =
                new ArrayList<>(
                        Arrays.asList(
                                null,
                                "",
                                "5",
                                "[]",
                                "null",
                                "{",
                                good + good,
                                good + "x",
                                "~~~json\n" + good + "\n~~~",
                                " ".repeat(4096) + good,
                                "{\"score\":4}",
                                "{\"reason\":\"pass\"}",
                                "{\"score\":1,\"score\":5,\"reason\":\"private\"}",
                                "{\"score\":4,\"reason\":\"private\",\"logprobs\":{\"5\":0}}",
                                "{\"score\":4,\"reason\":null}",
                                "{\"score\":4,\"reason\":1}"));
        for (String v :
                List.of(
                        "0",
                        "6",
                        "-1",
                        "4.0",
                        "1e0",
                        "true",
                        "[]",
                        "\"4\"",
                        "4294967300",
                        "NaN",
                        "null")) invalid.add(good.replace("5", v));
        for (String v : List.of("", "   ", "\u200b", "a\\u0000b", "a".repeat(241)))
            invalid.add(good.replace("private", v));
        for (String raw : invalid) {
            var failure = assertThrows(IllegalArgumentException.class, () -> EvalEngine.judge(raw));
            assertFalse(failure.getMessage().contains("private"));
            assertNull(failure.getCause());
        }
    }

    @Test
    void scoreIsTheConditionalExpectationNotTheMostLikelyDigit() {
        assertEquals(
                .854,
                GradeMath.logprobScore(
                        Map.of(4, Math.log(.67), 5, Math.log(.30), 3, Math.log(.03))),
                1e-12);
        assertEquals(.9, GradeMath.logprobScore(Map.of(4, -10000d, 5, -10000d)), 1e-12);
        assertEquals(.4, GradeMath.logprobScore(Map.of(2, -.1)), 1e-12);
        for (var bad :
                List.of(
                        Map.<Integer, Double>of(),
                        Map.of(0, -1d),
                        Map.of(6, 0d),
                        Map.of(4, 1d),
                        Map.of(1, Double.NEGATIVE_INFINITY),
                        Map.of(1, Double.NaN),
                        Map.of(1, 0d, 2, 0d)))
            assertThrows(IllegalArgumentException.class, () -> GradeMath.logprobScore(bad));
    }

    private static final String RAW =
            """
            {"choices":[{"message":{"content":" 4"},"logprobs":{"content":[
              {"token":" "},
              {"token":"4","top_logprobs":[
                  {"token":"4","logprob":-1.3862943611198906},
                  {"token":" 4","logprob":-1.3862943611198906},
                  {"token":"5","logprob":-1.3862943611198906},
                  {"token":"?","logprob":-1.3862943611198906}
              ]}
            ]}}]}
            """;

    @Test
    void completionUsesOnlyTheGradePositionAndMergesSpellingVariants() {
        var grade = GradeMath.fromCompletion(RAW);
        assertEquals(13d / 15, grade.score(), 1e-12);
        assertTrue(grade.reason().contains("top-k"));
        var fallback =
                GradeMath.fromCompletion("{\"choices\":[{\"message\":{\"content\":\"4\"}}]}");
        assertEquals(.8, fallback.score());
        assertTrue(fallback.reason().contains("未返回概率"));
    }

    @Test
    void invalidProviderMetadataNeverSilentlyFallsBack() {
        for (var malformed :
                List.of(
                        "{}",
                        RAW.replace(" 4", "4"),
                        RAW.replace("-1.3862943611198906", "0"),
                        RAW.replace("\"content\":\" 4\"", "\"content\":\" 3\""),
                        RAW.replace("\"content\":\" 4\"", "\"content\":4"),
                        RAW.replace("\"token\":\"4\"", "\"token\":\"3\""),
                        RAW.replace("top_logprobs", "missing"),
                        RAW.replace("-1.3862943611198906", "\"-1\""))) {
            assertThrows(IllegalArgumentException.class, () -> GradeMath.fromCompletion(malformed));
        }
        assertThrows(IllegalArgumentException.class, () -> EvalEngine.judge(RAW));
        assertThrows(
                IllegalArgumentException.class,
                () -> GradeMath.fromCompletion("{\"score\":5,\"reason\":\"ok\"}"));
    }
}
