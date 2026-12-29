package io.cloudweave.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalModel.*;
import io.cloudweave.evaluation.EvalRecords.*;
import io.cloudweave.evaluation.SemanticProbe.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.*;

class SemanticProbeTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final SemanticProbe PROBE = new SemanticProbe();
    static final EvaluationContext MANUAL = new EvaluationContext(null, List.of());
    static final Input LINK = new Input("case-a", null, null, null, null, 1d, .6, 3, 0d);
    static final String REPLY =
            """
{"relevance":[5,5,1],"answerRelevance":5,"claims":[{"text":"东区修复时限为24小时","verdict":"SUPPORTED","evidence":[{"index":1,"quote":"东区修复时限为24小时"}],"gold":"SUPPORTED","goldQuote":"东区修复时限为24小时"},{"text":"免收上门费","verdict":"SUPPORTED","evidence":[{"index":2,"quote":"东区免收上门费"}],"gold":"SUPPORTED","goldQuote":"免收上门费"}]}
""";

    static final class Fixture {
        final ObjectNode data = JSON.valueToTree(PROBE.example());
        final ObjectNode response;

        Fixture() {
            try {
                response = (ObjectNode) JSON.readTree(REPLY);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }

        ObjectNode claim(int n) {
            return (ObjectNode) response.get("claims").get(n);
        }

        ObjectNode quote(int n) {
            return (ObjectNode) claim(n).get("evidence").get(0);
        }

        ArrayNode claims() {
            return (ArrayNode) response.get("claims");
        }

        ArrayNode contexts() {
            return (ArrayNode) data.get("contexts");
        }

        Input input() {
            return JSON.convertValue(data, Input.class);
        }

        Assessment grade() {
            return PROBE.interpret(input(), MANUAL, response);
        }

        void noGold(int n) {
            claim(n).put("gold", "INSUFFICIENT").put("goldQuote", "");
        }
    }

    @Test
    void normalExampleDoesNotDiscloseDataOrThresholds() throws Exception {
        var f = new Fixture();
        var payload = JSON.<ObjectNode>valueToTree(PROBE.prepare(f.input(), MANUAL));
        assertEquals(4, payload.size());
        for (var key : List.of("question", "answer", "contexts", "reference"))
            assertEquals(f.data.get(key), payload.get(key));
        assertFalse(PROBE.system().contains("东区"));
        assertFalse(PROBE.system().contains("minContext"));
        Assessment a = f.grade();
        assertTrue(a.passed());
        assertEquals(1d, a.metrics().get("忠实度"));
        assertEquals(11d / 15, a.metrics().get("上下文相关性"));
        assertEquals(0d, a.metrics().get("噪声致错率"));
        String serialized = JSON.writeValueAsString(a);
        for (var word : List.of("东区", "上门费", "小时", "西区", "quote"))
            assertFalse(serialized.contains(word));
        JsonNode c = JSON.valueToTree(a.detail()).path("claims").get(1);
        assertEquals(2, c.get("citations").get(0).get("index").asInt());
        assertEquals(
                "免收上门费",
                f.input().answer().substring(c.get("start").asInt(), c.get("end").asInt()));
    }

    static Fixture variant(String mode) {
        var f = new Fixture();
        switch (mode) {
            case "OK" -> {}
            case "CONTRA" -> {
                f.contexts().set(1, TextNode.valueOf("东区必须支付上门费。"));
                f.claim(1).put("verdict", "CONTRADICTED");
                f.quote(1).put("quote", "东区必须支付上门费");
            }
            case "LACK" -> {
                f.contexts().set(1, TextNode.valueOf("东区使用专属客服。"));
                f.claim(1).put("verdict", "INSUFFICIENT").putArray("evidence");
            }
            case "FORGED" -> f.quote(1).put("quote", "私密内容");
            case "WRONG_INDEX" -> f.quote(1).put("index", 1);
            case "FORGED_GOLD" -> f.claim(1).put("goldQuote", "私密内容");
            case "OMIT" -> f.claims().remove(1);
            case "EXTRA" -> f.claim(0).put("prompt", "私密内容");
            case "TYPE" -> f.response.put("answerRelevance", "5");
            case "REWRITE" -> f.claim(1).put("text", "免上门费");
            case "DUPLICATE" -> f.claims().add(f.claim(1).deepCopy());
            case "GOLD" -> {
                f.data.put("reference", "东区修复时限为24小时，必须支付上门费。");
                f.claim(1).put("gold", "CONTRADICTED").put("goldQuote", "必须支付上门费");
            }
            case "LOW_CONTEXT" -> f.response.putArray("relevance").add(3).add(3).add(1);
            case "NOISE" -> f.response.putArray("relevance").add(5).add(2).add(5);
            case "MERGED" -> {
                f.claims().remove(1);
                f.claim(0).put("text", f.data.get("answer").textValue());
            }
            case "NULL_GOLD" -> f.claim(1).putNull("gold");
            default -> throw new AssertionError();
        }
        return f;
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "FORGED",
                "WRONG_INDEX",
                "FORGED_GOLD",
                "OMIT",
                "EXTRA",
                "TYPE",
                "REWRITE",
                "DUPLICATE",
                "MERGED",
                "NULL_GOLD"
            })
    void invalidEvidenceCannotBeScored(String mode) {
        var f = variant(mode);
        bad(f);
    }

    static void bad(Fixture f) {
        var error = assertThrows(Fault.class, f::grade);
        assertEquals(400, error.status);
        assertFalse(error.getMessage().contains("私密内容"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "EMPTY",
                "OVER",
                "BLANK",
                "NO_EVIDENCE",
                "NO_QUOTE",
                "NOT_TEXT",
                "NO_REFERENCE",
                "NULL_ROW",
                "NULL_CITATION",
                "GAP",
                "TAIL",
                "GOLD_QUOTE",
                "REPEATED",
                "FALSE_INSUFFICIENT",
                "BAD_LABEL",
                "INDEX_OVERFLOW",
                "DECIMAL",
                "INDEX_ZERO",
                "NEGATIVE",
                "HIGH",
                "LOW",
                "RELEVANCE_SIZE",
                "RATING_ZERO",
                "FLAT",
                "EXTRA_FIELD",
                "UNKNOWN",
                "LONG",
                "EMPTY_GOLD",
                "ROOT_EXTRA",
                "NULL_SCORE",
                "SKIPPED_NEGATION"
            })
    void malformedResponsesRejectUnsafeStructures(String mode) {
        var f = new Fixture();
        switch (mode) {
            case "EMPTY" -> f.claims().removeAll();
            case "OVER" -> {
                while (f.claims().size() <= 16) f.claims().add(f.claim(0));
            }
            case "BLANK" -> f.claim(0).put("text", " ");
            case "NO_EVIDENCE" -> f.claim(0).putArray("evidence");
            case "NO_QUOTE" -> f.quote(0).put("quote", "。");
            case "NOT_TEXT" -> f.quote(0).put("quote", 24);
            case "NO_REFERENCE" -> f.data.remove("reference");
            case "NULL_ROW" -> f.claims().addNull();
            case "NULL_CITATION" -> ((ArrayNode) f.claim(0).get("evidence")).addNull();
            case "GAP" -> f.data.put("answer", "东区修复时限为24小时，另收50元，免收上门费。");
            case "TAIL" -> f.data.put("answer", "东区修复时限为24小时，免收上门费。承诺赔偿。");
            case "GOLD_QUOTE" -> f.claim(1).put("gold", "INSUFFICIENT");
            case "REPEATED" -> ((ArrayNode) f.claim(0).get("evidence")).add(f.quote(0));
            case "FALSE_INSUFFICIENT" -> f.claim(0).put("verdict", "INSUFFICIENT");
            case "BAD_LABEL" -> f.claim(1).put("verdict", "supported");
            case "INDEX_OVERFLOW" -> f.quote(1).put("index", 4294967298L);
            case "DECIMAL" -> f.quote(1).put("index", 2.0);
            case "INDEX_ZERO" -> f.quote(1).put("index", 0);
            case "NEGATIVE" -> f.quote(1).put("index", -1);
            case "HIGH" -> f.quote(1).put("index", 4);
            case "LOW" -> f.response.put("answerRelevance", 0);
            case "RELEVANCE_SIZE" -> f.response.putArray("relevance").add(1);
            case "RATING_ZERO" -> f.response.putArray("relevance").add(1).add(0).add(6);
            case "FLAT" -> f.response.put("relevance", 5);
            case "EXTRA_FIELD" -> f.quote(1).put("extra", "x");
            case "UNKNOWN" -> f.claim(1).put("gold", "UNKNOWN");
            case "LONG" -> f.quote(1).put("quote", "a".repeat(501));
            case "EMPTY_GOLD" -> f.claim(0).put("goldQuote", "");
            case "ROOT_EXTRA" -> f.response.put("score", 1.0);
            case "NULL_SCORE" -> f.response.putArray("relevance").addNull().add(1).add(3);
            case "SKIPPED_NEGATION" -> f.data.put("answer", "东区修复时限为24小时，不免收上门费。");
        }
        bad(f);
    }

    @Test
    void contradictionCannotBeAveragedAwayButInsufficientIsReported() {
        var f = variant("CONTRA");
        f.data.put("minFaithfulness", .5);
        var a = f.grade();
        assertFalse(a.passed());
        assertEquals(.5, a.metrics().get("上下文矛盾率"));
        f = variant("LACK");
        assertFalse(f.grade().passed());
        f.data.put("minFaithfulness", .5);
        a = f.grade();
        assertTrue(a.passed());
        assertEquals(.5, a.metrics().get("未获支持率"));
        assertEquals(0d, a.metrics().get("上下文矛盾率"));
        f = variant("GOLD");
        assertFalse(f.grade().passed());
        assertEquals(1d, f.grade().metrics().get("忠实度"));
        assertFalse(variant("LOW_CONTEXT").grade().passed());
    }

    @Test
    void noiseExposureAndAttributionAreDifferent() {
        var f = variant("NOISE");
        var a = f.grade();
        assertFalse(a.passed());
        assertEquals(.5, a.metrics().get("仅噪声支持率"));
        assertEquals(0d, a.metrics().get("噪声致错率"));
        f.data.put("maxNoise", .5);
        assertTrue(f.grade().passed());
        f.data.put("maxNoise", 0).put("noiseBelow", 2);
        assertTrue(f.grade().passed());
        f = variant("GOLD");
        f.data.put("maxNoise", 1);
        f.response.putArray("relevance").add(5).add(2).add(5);
        a = f.grade();
        assertFalse(a.passed());
        assertEquals(.5, a.metrics().get("噪声致错率"));
        f.contexts().set(0, TextNode.valueOf("东区修复时限为24小时。免收上门费。"));
        ((ArrayNode) f.claim(1).get("evidence")).addObject().put("index", 1).put("quote", "免收上门费");
        a = f.grade();
        assertEquals(0d, a.metrics().get("噪声致错率"));
        assertEquals(0d, a.metrics().get("仅噪声支持率"));
    }

    @Test
    void missingGoldDoesNotPretendToMeasureError() {
        var f = new Fixture();
        f.noGold(0);
        assertTrue(f.grade().metrics().containsKey("噪声致错率下界"));
        f.noGold(1);
        assertEquals(0d, f.grade().metrics().get("参考可判率"));
        assertFalse(f.grade().metrics().containsKey("噪声致错率"));
        f.data.remove("reference");
        assertTrue(f.grade().passed());
        assertFalse(f.grade().metrics().containsKey("参考可判率"));
    }

    @Test
    void duplicateStatementWithDifferentPunctuationStillFails() {
        var f = new Fixture();
        f.data.put("answer", "免收上门费，免收上门费。");
        f.claim(0).put("text", "免收上门费，");
        f.claim(1).put("text", "免收上门费。");
        bad(f);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "EMPTY",
                "LARGE",
                "BLANK",
                "TOO_MANY",
                "MISSING",
                "NO_ANSWER",
                "LIMIT",
                "EXCESS",
                "HIGH",
                "ZERO",
                "NEGATIVE",
                "LOW",
                "EMPTY_REF",
                "CASE_ID"
            })
    void badRequestsRejectBeforeDispatch(String mode) {
        var f = new Fixture();
        switch (mode) {
            case "EMPTY" -> f.contexts().removeAll();
            case "LARGE" -> f.contexts().add("a".repeat(4001));
            case "BLANK" -> f.contexts().add(" ");
            case "TOO_MANY" -> {
                while (f.contexts().size() < 13) f.contexts().add("x");
            }
            case "MISSING" -> f.data.remove("question");
            case "NO_ANSWER" -> f.data.put("answer", "");
            case "LIMIT" -> f.data.put("answer", "答".repeat(2401));
            case "EXCESS" -> {
                for (int i = 0; i < 3; i++) f.contexts().add("a".repeat(4000));
            }
            case "HIGH" -> f.data.put("maxNoise", 1.1);
            case "ZERO" -> f.data.put("minFaithfulness", 0d);
            case "NEGATIVE" -> f.data.put("minContext", -.1);
            case "LOW" -> f.data.put("noiseBelow", 1);
            case "EMPTY_REF" -> f.data.put("reference", " ");
            case "CASE_ID" -> f.data.put("caseId", "case-a");
        }
        assertThrows(Fault.class, () -> PROBE.prepare(f.input(), MANUAL));
    }

    private static EvaluationContext batch(String mode, String fault) {
        var id = UUID.randomUUID();
        var ex = PROBE.example();
        var q =
                new Question(
                        "case-a",
                        ex.question(),
                        Map.of("secret", "private"),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        false,
                        ex.reference());
        var j =
                new Job(
                        UUID.randomUUID(),
                        "private",
                        id,
                        mode,
                        null,
                        null,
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
                        "case-a",
                        ex.answer(),
                        List.of("x", "y", "z"),
                        fault.equals("empty") ? List.of() : ex.contexts(),
                        List.of(),
                        null,
                        null,
                        false,
                        0,
                        0,
                        0,
                        fault.equals("failed") ? "failed" : "completed",
                        null);
        var suite =
                new Suite(
                        id,
                        "suite",
                        "suite",
                        1,
                        fault.equals("duplicate") ? List.of(q, q) : List.of(q),
                        null,
                        null);
        var detail = new Detail(j, List.of(new Sample(t, List.of())), null, List.of());
        return new EvaluationContext(
                null,
                fault.equals("multi") ? List.of(detail, detail) : List.of(detail),
                fault.equals("missing") ? Map.of() : Map.of(id, suite),
                Map.of());
    }

    @Test
    void linkedReplayUsesPinnedQuestionAndCompleteAnswerOnly() {
        var context = batch("REPLAY", "ok");
        assertEquals(PROBE.prepare(PROBE.example(), MANUAL), PROBE.prepare(LINK, context));
        assertTrue(PROBE.interpret(LINK, context, new Fixture().response).passed());
        assertThrows(Fault.class, () -> PROBE.prepare(PROBE.example(), context));
        assertThrows(Fault.class, () -> PROBE.prepare(LINK, batch("LIVE", "ok")));
        for (String mode : List.of("empty", "duplicate", "missing", "multi", "failed"))
            assertThrows(Fault.class, () -> PROBE.prepare(LINK, batch("REPLAY", mode)));
    }

    @Test
    void decimalPointMayNotBeRemovedOrUsedToManufactureExtraClaims() {
        var f = new Fixture();
        f.data.put("answer", "价格1.2，价格12");
        f.claim(0).put("text", "价格1.2");
        f.claim(1).put("text", "价格12");
        for (int i = 0; i < 2; i++) {
            String text = f.claim(i).get("text").textValue();
            f.contexts().set(i, TextNode.valueOf(text));
            f.quote(i).put("quote", text);
            f.noGold(i);
        }
        f.data.remove("reference");
        assertTrue(f.grade().passed());
        f.data.put("answer", "价格1.2");
        f.claim(0).put("text", "价格1");
        f.claim(1).put("text", "2");
        bad(f);
        f.data.put("answer", "上门免费");
        f.claim(0).put("text", "上");
        f.claim(1).put("text", "门免费");
        bad(f);
    }
}
