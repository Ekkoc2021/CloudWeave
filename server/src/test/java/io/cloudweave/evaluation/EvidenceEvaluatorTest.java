package io.cloudweave.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalInputs.*;
import io.cloudweave.evaluation.EvalModel.*;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

class EvidenceEvaluatorTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> BASE = List.of("execution", "task", "abstention");
    private static final UUID SUITE = UUID.randomUUID();

    private static Policy policy(String... gates) {
        var required = new ArrayList<>(BASE);
        required.addAll(List.of(gates));
        return new Policy(.9, 1, .05, 5000, 8_000_000, required);
    }

    record Input(Question q, Trace t) {
        Sample score() {
            return new Sample(t, new EvalEngine().evaluate(q, t));
        }

        Double value(String key) {
            return score().metrics().stream()
                    .filter(m -> key.equals(m.key()))
                    .findFirst()
                    .orElseThrow()
                    .score();
        }
    }

    static final class Fixture {
        private final JsonNode spec;
        final ObjectNode question, trace;

        Fixture() throws IOException {
            spec = JSON.readTree(Path.of("../docs/verification/35-example.json").toFile());
            question = (ObjectNode) spec.at("/questions/0");
            trace = (ObjectNode) spec.at("/traces/0");
        }

        ObjectNode gold(int n) {
            return (ObjectNode) question.at("/checks/memory/" + n);
        }

        ObjectNode turn(int n) {
            return (ObjectNode) trace.at("/observations/memory/" + n);
        }

        ObjectNode plan(int n) {
            return (ObjectNode) question.at("/checks/mcp/" + n);
        }

        ObjectNode step(int n) {
            return (ObjectNode) trace.at("/observations/mcp/" + n);
        }

        Draft draft(Policy policy) {
            return new Draft(
                            "sample",
                            "示例",
                            0,
                            List.of(JSON.convertValue(question, Question.class)),
                            policy)
                    .checked();
        }

        Input replay() {
            var qs = draft(policy()).questions();
            var traces = List.of(JSON.convertValue(trace, Trace.class));
            var request = new Launch(SUITE, "回放", null, null, traces, 1).checked(qs);
            return new Input(qs.getFirst(), request.traces().getFirst());
        }

        void invalid() {
            assertEquals(400, assertThrows(Fault.class, this::replay).status);
        }
    }

    @Test
    void exampleRoundTripsAndAllTenMetricsPass() throws Exception {
        var f = new Fixture();
        var sample = f.replay();
        assertEquals(sample, JSON.readValue(JSON.writeValueAsBytes(sample), Input.class));
        var keys = new ArrayList<>(MemoryEvaluator.KEYS);
        keys.addAll(McpEvaluator.KEYS);
        assertEquals(10, new HashSet<>(keys).size());
        assertEquals(30, sample.score().metrics().size());
        for (var key : keys) assertEquals(1d, sample.value(key), key);
        var gate = policy(keys.toArray(String[]::new));
        assertTrue(EvalReports.summarize(List.of(sample.score()), f.draft(gate).policy()).passed());
        assertThrows(
                UnsupportedOperationException.class, () -> sample.q().checks().memory().clear());
        assertThrows(
                UnsupportedOperationException.class,
                () -> sample.t().observations().mcp().getFirst().args().clear());
    }

    @Test
    void legacyShapeKeepsOriginalKeysAndReplayIdentity() throws Exception {
        var f = new Fixture();
        f.question.remove("checks");
        f.trace.remove("observations");
        var old = f.replay();
        assertEquals(20, old.score().metrics().size());
        assertFalse(JSON.valueToTree(old.q()).has("checks"));
        assertFalse(JSON.valueToTree(old.t()).has("observations"));
        assertThrows(Fault.class, () -> f.draft(policy("memoryAccuracy")));
        assertThrows(Fault.class, () -> f.draft(policy("mcpProtocol")));
    }

    @Test
    void rejectsInventedLiveEvidenceAndUnobservableJudgeCombinations() throws Exception {
        var f = new Fixture();
        assertThrows(Fault.class, () -> f.draft(policy("judge")));
        var online = new Launch(SUITE, "执行", "assistant", null, null, 0);
        assertThrows(Fault.class, () -> online.checked(f.draft(policy()).questions()));
    }

    @Test
    void missingFramesOrDimensionsCannotSilentlyPass() throws Exception {
        var f = new Fixture();
        f.trace.remove("observations");
        f.invalid();
        f = new Fixture();
        f.question.remove("checks");
        f.invalid();
        f = new Fixture();
        f.turn(1).remove("recalled");
        f.invalid();
        f = new Fixture();
        f.turn(2).put("turn", 4);
        f.invalid();
        f = new Fixture();
        ((ObjectNode) f.trace.get("observations")).remove("mcp");
        f.invalid();
        f = new Fixture();
        ((ArrayNode) f.trace.at("/observations/memory")).remove(0);
        f.invalid();
    }

    @Test
    void emptyButObservedListsAreNegativeExamples() throws Exception {
        var f = new Fixture();
        for (int i = 0; i < 3; i++) {
            f.turn(i).putArray("recalled");
            f.turn(i).putArray("used");
        }
        ((ObjectNode) f.trace.get("observations")).putArray("mcp");
        f.trace.putArray("tools");
        var input = f.replay();
        for (var key : MemoryEvaluator.KEYS) assertEquals(0d, input.value(key), key);
        for (var key : McpEvaluator.KEYS) assertEquals(0d, input.value(key), key);
    }

    @Test
    void mutationAndStabilityAreSeparateDecisions() throws Exception {
        var f = new Fixture();
        f.turn(2).set("used", f.turn(0).get("used").deepCopy());
        var input = f.replay();
        assertEquals(1d, input.value("task"));
        assertEquals(1d, input.value("memoryAccuracy"));
        assertEquals(2d / 3, input.value("memoryRecency"));
        assertEquals(1d, input.value("memoryConflict"));
        assertEquals(0d, input.value("memoryConsistency"));
        f.turn(1).set("used", f.turn(0).get("used").deepCopy());
        input = f.replay();
        assertEquals(0d, input.value("memoryConflict"));
        assertEquals(1d / 3, input.value("memoryRecency"));
        assertEquals(0d, input.value("memoryConsistency"));
    }

    @Test
    void unrelatedAndStaleMemoriesDoNotEarnCurrentCredit() throws Exception {
        var f = new Fixture();
        ((ObjectNode) f.turn(1).at("/recalled/0")).put("slot", "irrelevant");
        ((ArrayNode) f.turn(2).get("used")).add(f.turn(0).at("/used/0").deepCopy());
        var sample = f.replay();
        assertEquals(2d / 3, sample.value("memoryRelevance"));
        assertEquals(2d / 3, sample.value("memoryAccuracy"));
        assertEquals(1d / 3, sample.value("memoryRecency"));
        assertEquals(0d, sample.value("memoryConflict"));
    }

    @Test
    void invalidVersionsAliasesAndDuplicatesAreRejected() throws Exception {
        var f = new Fixture();
        f.gold(1).put("version", 1);
        f.invalid();
        f = new Fixture();
        f.gold(2).put("turn", 2);
        f.invalid();
        f = new Fixture();
        f.gold(2).put("alias", "v_center").put("version", 3);
        f.invalid();
        f = new Fixture();
        f.gold(2).put("alias", "原文");
        f.invalid();
        f = new Fixture();
        ((ArrayNode) f.turn(1).get("used")).add(f.turn(1).at("/used/0").deepCopy());
        f.invalid();
        f = new Fixture();
        f.turn(1).put("turn", 1);
        f.invalid();
        f = new Fixture();
        ((ObjectNode) f.turn(1).at("/used/0")).put("alias", "v_123");
        f.invalid();
    }

    @Test
    void protocolArgumentsBudgetAndFallbackCanFailIndependently() throws Exception {
        var f = new Fixture();
        ((ObjectNode) f.step(1).get("args")).put("ticket", "integer:v_case");
        assertEquals(.5, f.replay().value("mcpArguments"));
        f.step(0).put("action", "RETURN");
        f.step(1).put("latencyMs", 401).put("protocol", "2024-11-05");
        var actual = f.replay();
        assertEquals(1d, actual.value("mcpSelection"));
        assertEquals(1d, actual.value("mcpSequence"));
        assertEquals(.5, actual.value("mcpProtocol"));
        assertEquals(0d, actual.value("mcpRecovery"));
        assertEquals(1d, actual.value("tools"));
    }

    @Test
    void rightSetWrongOrderOrExtraAttemptReducesScores() throws Exception {
        var f = new Fixture();
        var steps = (ArrayNode) f.trace.at("/observations/mcp");
        steps.add(steps.remove(0));
        var wrongOrder = f.replay();
        assertEquals(1d, wrongOrder.value("mcpSelection"));
        assertEquals(0d, wrongOrder.value("mcpSequence"));
        steps.add(steps.get(1).deepCopy());
        assertEquals(2d / 3, f.replay().value("mcpSelection"));
        f.trace.putArray("tools");
        f.invalid();
    }

    @Test
    void rejectsSensitiveFieldsUnsupportedDataAndInconsistentGoldPlans() throws Exception {
        for (String field :
                List.of("password", "authorization", "access_token", "api_key", "credential")) {
            var f = new Fixture();
            ((ObjectNode) f.step(1).get("args")).put(field, "string:v_code");
            f.invalid();
        }
        for (String value : List.of("unmasked", "string:WO-21", "string:v_123", "object:v_case")) {
            var f = new Fixture();
            ((ObjectNode) f.step(0).get("args")).put("ticket", value);
            f.invalid();
        }
        var f = new Fixture();
        f.plan(0).put("outcome", "DENIED");
        f.invalid();
        f = new Fixture();
        f.step(0).remove("latencyMs");
        f.invalid();
        f = new Fixture();
        f.plan(0).put("action", "RETRY");
        f.invalid();
        f = new Fixture();
        f.step(0).put("protocol", "2025-02-30");
        f.invalid();
        f = new Fixture();
        f.step(0).put("server", "https://example.invalid");
        f.invalid();
        f = new Fixture();
        f.plan(1).put("tool", "changed");
        f.invalid();
    }

    @Test
    void onlyConfiguredDimensionsAreEmittedAndFailuresDoNotEarnCredit() throws Exception {
        for (String excluded : List.of("memory", "mcp")) {
            var f = new Fixture();
            ((ObjectNode) f.question.get("checks")).remove(excluded);
            ((ObjectNode) f.trace.get("observations")).remove(excluded);
            assertEquals(25, f.replay().score().metrics().size());
        }
        var f = new Fixture();
        f.trace.put("status", "failed");
        var input = f.replay();
        for (var key : MemoryEvaluator.KEYS) assertNull(input.value(key));
        for (var key : McpEvaluator.KEYS) assertNull(input.value(key));
    }

    @Test
    void detailedGatesExposeRegressionsHiddenByTheSameFinalAnswer() throws Exception {
        var f = new Fixture();
        var before = f.replay().score();
        f.turn(2).set("used", f.turn(0).get("used").deepCopy());
        ((ObjectNode) f.step(1).get("args")).put("ticket", "integer:v_case");
        var after = f.replay().score();
        var control = EvalReports.summarize(List.of(after), policy());
        assertTrue(control.passed());
        var gate = policy("memoryConsistency", "mcpArguments");
        var report = EvalReports.summarize(List.of(after), gate);
        assertFalse(report.passed());
        var comparison = EvalReports.compare(List.of(before), List.of(after), gate);
        assertFalse(comparison.passed());
        assertEquals(3, comparison.regressed());
        assertEquals(0, comparison.improved());
        for (var key : List.of("memoryConsistency", "memoryRecency", "mcpArguments")) {
            var delta =
                    comparison.deltas().stream()
                            .filter(d -> d.key().equals(key))
                            .findFirst()
                            .orElseThrow();
            assertEquals(List.of("route-case"), delta.regressions());
        }
    }
}
