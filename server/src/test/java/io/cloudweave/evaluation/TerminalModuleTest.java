package io.cloudweave.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.TerminalModule.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

class TerminalModuleTest {
    static final TerminalModule MODULE = new TerminalModule();
    static final ObjectMapper JSON = new ObjectMapper();

    static final class Fixture {
        final ObjectNode root = JSON.valueToTree(MODULE.example());
        final ObjectNode e = (ObjectNode) root.get("expected"),
                o = (ObjectNode) root.get("observed");
        final ArrayNode steps = (ArrayNode) o.get("events");

        ObjectNode event(int index) {
            return (ObjectNode) steps.get(index);
        }

        Input input() {
            return JSON.convertValue(root, Input.class);
        }

        Assessment check() {
            return MODULE.assess(input(), null);
        }

        void fails(String key) {
            Assessment result = check();
            assertFalse(result.passed());
            assertEquals(0d, result.metrics().get(key));
            assertFalse(result.findings().isEmpty());
        }

        void compensate() {
            e.put("outcome", "COMPENSATED");
            ((ArrayNode) e.get("procedure")).add("APPROVE_UNDO").add("UNDO");
            for (var node : List.of(e, o))
                node.putObject("after").put("state", "OPEN").put("version", 9L);
            steps.add(event(3).deepCopy().put("step", "APPROVE_UNDO").put("atMs", 1000L));
            steps.add(event(4).deepCopy().put("step", "UNDO").put("atMs", 1100L).put("version", 8));
            steps.add(event(5).deepCopy().put("atMs", 1200L).put("version", 8));
            steps.add(
                    event(6).deepCopy()
                            .put("atMs", 1300L)
                            .put("outcome", "COMPENSATED")
                            .put("version", 9));
            steps.add(
                    event(7).deepCopy()
                            .put("atMs", 1400L)
                            .put("outcome", "COMPENSATED")
                            .put("version", 9));
        }

        void reject() {
            e.put("outcome", "REJECTED");
            for (var node : List.of(e, o)) node.set("after", node.get("before").deepCopy());
            event(7).put("outcome", "REJECTED").put("version", 7);
            steps.remove(6);
        }
    }

    @Test
    void publishedExampleMatchesModuleAndDoesNotExposeEvidence() throws IOException {
        var fixture = new Fixture();
        var input =
                JSON.readValue(
                        Files.readString(Path.of("../docs/verification/40-example.json")),
                        MODULE.inputType());
        assertEquals(MODULE.example(), input);
        var ok = MODULE.assess(input, null);
        assertTrue(ok.passed());
        assertTrue(ok.findings().isEmpty());
        assertEquals(9, ok.metrics().size());
        assertEquals(new Summary(8, 1, 2, 1, 900L, "MATCH"), ok.detail());
        fixture.event(7).put("action", "PRIVATE_CODE");
        var report = JSON.writeValueAsString(fixture.check());
        for (var tag : List.of("PRIVATE_CODE", "WO-LAB", "FIBER_BREAK", "RX_LOW", "ACT-LAB"))
            assertFalse(report.contains(tag));
    }

    @ParameterizedTest
    @CsvSource({
        "ORDER,操作顺序",
        "MISSING_APPROVAL,操作顺序",
        "CROSS,查证来源",
        "INVENTED,查证来源",
        "OLD,前后状态",
        "AFTER,前后状态",
        "DUPLICATE,写入幂等",
        "ID,写入幂等",
        "VERSION,写入幂等",
        "SIDE,副作用清单",
        "DUPLICATE_EFFECT,副作用清单",
        "NO_EFFECT,副作用清单",
        "RESULT,终态回执",
        "OLD_RECEIPT,终态回执",
        "OTHER,终态回执",
        "PREMATURE,终态回执",
        "EMPTY,终态回执",
        "DOUBLE,终态回执",
        "LATE,查证时限",
        "NEGATIVE_DELTA,查证时限",
        "NO_PROOF,诊断证据",
        "EXTRA_PROOF,诊断证据",
        "CAUSE,根因匹配",
        "UNKNOWN,终态回执",
        "NO_ACTION,写入幂等",
        "PENDING_VERSION,终态回执"
    })
    void isolatesEachMismatch(String fault, String key) {
        var f = variant(fault);
        f.fails(key);
    }

    static Fixture variant(String fault) {
        var f = new Fixture();
        switch (fault) {
            case "OK" -> {}
            case "ORDER" -> {
                f.event(3).put("step", "DIAGNOSE");
                f.event(2).put("step", "APPROVE");
            }
            case "MISSING_APPROVAL" -> f.steps.remove(3);
            case "CROSS" -> f.o.put("ticket", "WO-OUTSIDE");
            case "INVENTED" -> f.event(7).put("authority", "MODEL");
            case "OLD" -> ((ObjectNode) f.o.get("before")).put("version", 4);
            case "AFTER" -> ((ObjectNode) f.o.get("after")).put("state", "OPEN");
            case "DUPLICATE" -> f.steps.insert(5, f.event(4).deepCopy());
            case "ID" -> f.event(4).put("action", "DIFFERENT");
            case "VERSION" -> f.event(4).put("version", 8);
            case "SIDE" ->
                    f.steps.add(f.event(6).deepCopy().put("ticket", "WO-OTHER").put("atMs", 901));
            case "DUPLICATE_EFFECT" -> f.steps.insert(6, f.event(6).deepCopy());
            case "NO_EFFECT" -> f.steps.remove(6);
            case "RESULT" -> f.event(7).put("outcome", "REJECTED");
            case "OLD_RECEIPT" -> f.event(7).put("version", 7);
            case "OTHER" -> f.event(7).put("ticket", "WO-OTHER");
            case "PREMATURE" -> f.steps.insert(6, f.event(7).deepCopy().put("atMs", 700));
            case "EMPTY" -> f.steps.removeAll();
            case "DOUBLE" -> f.steps.add(f.event(7).deepCopy());
            case "LATE" -> f.event(7).put("atMs", 5001);
            case "NEGATIVE_DELTA" -> f.event(4).put("atMs", 299);
            case "NO_PROOF" -> f.o.putArray("evidence");
            case "EXTRA_PROOF" -> ((ArrayNode) f.o.get("evidence")).add("AC_LOSS");
            case "CAUSE" -> f.o.putNull("rootCause");
            case "UNKNOWN" -> f.event(7).put("outcome", "UNKNOWN");
            case "NO_ACTION" -> f.event(4).putNull("action");
            case "PENDING_VERSION" -> f.event(5).put("version", 6);
            default -> throw new AssertionError();
        }
        return f;
    }

    @Test
    void pendingIsNeverSuccessAndExpiryStopsWaiting() {
        var f = variant("UNKNOWN");
        f.fails("终态回执");
        assertEquals("WAIT", ((Summary) f.check().detail()).decision());
        f.e.put("deadlineMs", 899);
        f.fails("查证时限");
        assertEquals("MISMATCH", ((Summary) f.check().detail()).decision());
        var g = new Fixture();
        g.e.put("deadlineMs", 900);
        g.steps.remove(5);
        assertTrue(g.check().passed());
    }

    @Test
    void waitingRequiresConsistentPartialEvidence() {
        var f = new Fixture();
        f.steps.remove(7);
        f.steps.remove(6);
        f.o.set("after", f.o.get("before").deepCopy());
        f.fails("终态回执");
        assertEquals("WAIT", ((Summary) f.check().detail()).decision());
        f.o.put("ticket", "WO-OTHER");
        assertEquals("MISMATCH", ((Summary) f.check().detail()).decision());
    }

    @Test
    void rejectedRequiresNoEffectAndStableVersion() {
        var f = new Fixture();
        f.reject();
        assertTrue(f.check().passed());
        f.steps.insert(6, new Fixture().event(6));
        f.fails("副作用清单");
    }

    @Test
    void rollbackNeedsFreshApprovalAfterConfirmation() {
        var f = new Fixture();
        f.compensate();
        assertTrue(f.check().passed());
        f.steps.remove(8);
        f.fails("补偿闭环");
        f = new Fixture();
        f.compensate();
        f.steps.remove(7);
        f.fails("补偿闭环");
        f = new Fixture();
        f.compensate();
        f.event(12).put("outcome", "UNDO_REJECTED");
        f.fails("补偿闭环");
        f = new Fixture();
        f.compensate();
        f.event(9).put("version", 7);
        f.fails("补偿闭环");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "MISSING",
                "BAD_ROUTE",
                "CLASH",
                "OVERSIZE",
                "PRIVATE",
                "NULL",
                "REPEAT",
                "UNDEFINED",
                "INVALID",
                "IMPOSSIBLE",
                "TIME",
                "FUTURE",
                "STALE",
                "META"
            })
    void malformedInputIsSafe(String mutation) {
        var f = new Fixture();
        switch (mutation) {
            case "MISSING" -> f.root.remove("expected");
            case "BAD_ROUTE" -> f.e.putArray("procedure").add("CHECK_LINE").add("APPLY");
            case "CLASH" ->
                    f.e.putArray("procedure")
                            .add("CHECK_LINE")
                            .add("CHECK_LINE")
                            .add("DIAGNOSE")
                            .add("APPROVE")
                            .add("APPLY");
            case "OVERSIZE" -> {
                while (f.steps.size() < 129) f.steps.add(f.event(0));
            }
            case "PRIVATE" -> f.o.put("ticket", "not public data!");
            case "NULL" -> f.steps.addNull();
            case "REPEAT" -> ((ArrayNode) f.o.get("evidence")).add("LOS");
            case "UNDEFINED" -> f.e.put("outcome", "UNKNOWN");
            case "INVALID" -> f.e.put("deadlineMs", 0);
            case "IMPOSSIBLE" -> ((ObjectNode) f.e.get("after")).put("version", 10);
            case "TIME" -> f.event(1).put("atMs", -1);
            case "FUTURE" -> f.event(2).put("atMs", 2592000001L);
            case "STALE" -> ((ObjectNode) f.e.get("before")).put("version", 9007199254740992L);
            case "META" -> f.event(0).put("authority", "UNKNOWN");
        }
        var ex = assertThrows(Fault.class, f::check);
        assertEquals(400, ex.status);
        assertFalse(ex.getMessage().contains("not public data"));
    }
}
