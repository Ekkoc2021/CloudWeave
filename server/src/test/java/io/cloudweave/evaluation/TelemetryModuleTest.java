package io.cloudweave.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.TelemetryModule.*;
import io.cloudweave.identity.Actor;

import org.junit.jupiter.api.Test;

import java.util.*;

class TelemetryModuleTest {
    static final TelemetryModule MODULE = new TelemetryModule();
    static final EvaluationContext ADMIN =
            new EvaluationContext(
                    new Actor("lab", "app", "user", true, Set.of(), Set.of()), List.of());

    static Input input() {
        return MODULE.example();
    }

    static ArrayNode spans(Input data) {
        return (ArrayNode) data.otlp().at("/resourceSpans/0/scopeSpans/0/spans");
    }

    static ObjectNode span(Input data, int i) {
        return (ObjectNode) spans(data).get(i);
    }

    static ObjectNode value(ObjectNode node, String name) {
        for (var item : node.path("attributes"))
            if (name.equals(item.path("key").textValue())) return (ObjectNode) item.get("value");
        throw new AssertionError();
    }

    static Input batch(int count) {
        Input data = input();
        var template = spans(data).deepCopy();
        for (int i = 2; i <= count; i++) {
            var more = template.deepCopy();
            for (var s : more) ((ObjectNode) s).put("traceId", "%032x".formatted(i));
            value((ObjectNode) more.get(3), "cw.case_id").put("stringValue", "case-" + i);
            spans(data).addAll(more);
        }
        return data;
    }

    static Analysis inspect(Input data) {
        return (Analysis) MODULE.assess(data, ADMIN).detail();
    }

    static void blocked(Input data, String gap) {
        Assessment report = MODULE.assess(data, ADMIN);
        assertFalse(report.passed());
        var analysis = (Analysis) report.detail();
        assertNull(analysis.replay());
        assertTrue(analysis.chains().getFirst().gaps().contains(gap));
    }

    @Test
    void sdkFixtureMapsToExternalReplayWithoutIdentifiers() throws Exception {
        var data = input();
        var mapper = new ObjectMapper();
        span(data, 0).put("name", "secret-tool");
        span(data, 0)
                .withArray("attributes")
                .addObject()
                .put("key", "gen_ai.input.messages")
                .putObject("value")
                .put("stringValue", "private-content");
        var result =
                MODULE.assess(mapper.readValue(mapper.writeValueAsBytes(data), Input.class), ADMIN);
        assertTrue(result.passed());
        var report = (Analysis) result.detail();
        var chain = report.chains().getFirst();
        assertEquals(60, chain.elapsedMs());
        assertEquals(1, chain.handoffs());
        assertEquals(1, chain.toolCalls());
        assertEquals(100, chain.tokens());
        assertEquals(2000, chain.costNano());
        assertEquals(2, chain.steps().get(2).parent());
        assertTrue(chain.steps().get(1).handoff());
        var json = mapper.writeValueAsString(result);
        for (var word :
                List.of(
                        "private-content",
                        "secret-tool",
                        "router",
                        "worker",
                        "cw-synthetic",
                        span(data, 0).get("traceId").textValue(),
                        span(data, 0).get("spanId").textValue())) assertFalse(json.contains(word));
        var bundle = report.replay();
        var qs =
                List.of(
                        new EvalModel.Question(
                                "case-1",
                                "status",
                                Map.of(),
                                List.of("RESOLVED"),
                                List.of(),
                                List.of(),
                                List.of("tool-1"),
                                List.of(),
                                List.of(),
                                false,
                                ""));
        var replay =
                new EvalInputs.Launch(
                                bundle.suiteId(),
                                "fixture",
                                null,
                                null,
                                bundle.traces(),
                                0,
                                bundle.external())
                        .checked(qs);
        assertTrue(replay.replay());
        assertNull(replay.traces().getFirst().runId());
        assertNull(replay.traces().getFirst().skills());
        assertEquals("RESOLVED", replay.traces().getFirst().answer());
        assertThrows(
                Fault.class,
                () ->
                        new EvalInputs.Launch(
                                        bundle.suiteId(),
                                        "fixture",
                                        "agent",
                                        null,
                                        bundle.traces(),
                                        0,
                                        bundle.external())
                                .checked(qs));
    }

    @Test
    void authorizationAndEvidenceAreRequired() {
        var data = input();
        var viewer =
                new EvaluationContext(
                        new Actor("lab", "app", "user", false, Set.of(), Set.of()), List.of());
        assertEquals(403, assertThrows(Fault.class, () -> MODULE.assess(data, viewer)).status);
        value(span(data, 0), "cw.authorized").put("boolValue", false);
        blocked(data, "PERMISSION_DENIED");
        span(data, 0).withArray("attributes").remove(2);
        blocked(data, "PERMISSION_MISSING");
        span(data, 0).remove("status");
        blocked(data, "STATUS_UNSET");
        span(data, 1).putObject("status").put("code", 2);
        blocked(data, "SPAN_FAILED");
        span(data, 1).put("droppedEventsCount", 1);
        blocked(data, "DROPPED_DATA");
    }

    @Test
    void missingUsageDoesNotBecomeFreeOrEmitPartialBundle() {
        var data = batch(2);
        span(data, 1).withArray("attributes").remove(0);
        blocked(data, "COST_UNKNOWN");
        assertNull(inspect(data).chains().getFirst().costNano());
        assertEquals(.5, MODULE.assess(data, ADMIN).metrics().get("evidenceCoverage"));
        span(data, 1).withArray("attributes").remove(0);
        blocked(data, "TOKENS_UNKNOWN");
        assertNull(inspect(data).chains().getFirst().tokens());
    }

    @Test
    void parentsMayCrossScopesButNeverTraces() {
        var data = input();
        var moved = spans(data).remove(1);
        ((ArrayNode) data.otlp().at("/resourceSpans/0/scopeSpans"))
                .addObject()
                .putArray("spans")
                .add(moved);
        assertTrue(MODULE.assess(data, ADMIN).passed());
        ((ObjectNode) moved).put("traceId", "12345678123456781234567812345678");
        assertThrows(Fault.class, () -> inspect(data));
    }

    @Test
    void duplicateIdentityOrDetachedCycleIsInvalid() {
        var data = input();
        span(data, 2).set("parentSpanId", span(data, 1).get("spanId"));
        assertThrows(Fault.class, () -> inspect(data));
        var duplicate = input();
        spans(duplicate).add(span(duplicate, 0).deepCopy());
        assertThrows(Fault.class, () -> inspect(duplicate));
        var cases = batch(2);
        value(span(cases, 7), "cw.case_id").put("stringValue", "case-1");
        assertThrows(Fault.class, () -> inspect(cases));
    }

    @Test
    void malformedOrUnboundedInputFails() {
        var data = input();
        span(data, 1).put("endTimeUnixNano", "9999999999999999999");
        assertThrows(Fault.class, () -> inspect(data));
        span(data, 1).put("endTimeUnixNano", 1);
        assertThrows(Fault.class, () -> inspect(data));
        var extra = input();
        var attrs = span(extra, 0).withArray("attributes");
        attrs.add(attrs.get(0).deepCopy());
        assertThrows(Fault.class, () -> inspect(extra));
        var mixed = input();
        value(span(mixed, 1), "cw.cost_nano").put("boolValue", true);
        assertThrows(Fault.class, () -> inspect(mixed));
        var coercion = input();
        value(span(coercion, 1), "cw.cost_nano").put("intValue", 1.4);
        assertThrows(Fault.class, () -> inspect(coercion));
        var zero = input();
        span(zero, 0).put("spanId", "0".repeat(16));
        assertThrows(Fault.class, () -> inspect(zero));
        assertThrows(Fault.class, () -> inspect(batch(65)));
    }

    @Test
    void overlappingToolOrderAndAmbiguousAccountingAreBlocked() {
        var data = input();
        spans(data).add(span(data, 0).deepCopy().put("spanId", "aaaaaaaaaaaaaaaa"));
        blocked(data, "TOOL_ORDER_AMBIGUOUS");
        var parent = input();
        span(parent, 3).withArray("attributes").add(span(parent, 1).withArray("attributes").get(0));
        blocked(parent, "USAGE_OUTSIDE_MODEL");
        assertNull(inspect(parent).chains().getFirst().costNano());
        var nested = input();
        var chat = span(nested, 1);
        spans(nested)
                .add(
                        chat.deepCopy()
                                .put("spanId", "aaaaaaaaaaaaaaaa")
                                .put("parentSpanId", chat.get("spanId").textValue()));
        blocked(nested, "NESTED_MODEL_USAGE");
        assertNull(inspect(nested).chains().getFirst().tokens());
    }

    @Test
    void mappedOutcomesNeverReleaseArbitraryText() {
        var data = input();
        value(span(data, 3), "cw.outcome").put("stringValue", "ABSTAIN");
        assertTrue(inspect(data).replay().traces().getFirst().abstained());
        value(span(data, 3), "cw.outcome").put("stringValue", "arbitrary");
        blocked(data, "CASE_OR_OUTCOME_UNMAPPED");
        value(span(data, 0), "gen_ai.tool.name").put("stringValue", "sensitive-tool");
        blocked(data, "TOOL_ALIAS_UNMAPPED");
        assertFalse(inspect(data).toString().contains("sensitive-tool"));
    }
}
