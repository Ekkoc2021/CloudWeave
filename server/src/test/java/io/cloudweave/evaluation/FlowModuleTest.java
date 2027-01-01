package io.cloudweave.evaluation;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.FlowModule.*;
import io.cloudweave.identity.Actor;
import io.cloudweave.workflow.WorkflowsPort;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

class FlowModuleTest {
    static final FlowModule MODULE = new FlowModule(null);
    static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID ID = UUID.randomUUID();
    private static final Actor ACTOR =
            new Actor("project", "client", "user", true, Set.of(), Set.of());
    private static final EvaluationContext CONTEXT = new EvaluationContext(ACTOR, List.of());

    static final class Fixture {
        final ObjectNode root = JSON.valueToTree(MODULE.example());
        final ObjectNode plan = (ObjectNode) root.get("plan"),
                trace = (ObjectNode) root.get("trace");
        final ArrayNode path = (ArrayNode) plan.get("path"),
                points = (ArrayNode) trace.get("points"),
                attempts = (ArrayNode) trace.get("attempts");

        ObjectNode step(int i) {
            return (ObjectNode) path.get(i);
        }

        ObjectNode point(int i) {
            return (ObjectNode) points.get(i);
        }

        ObjectNode task(int i) {
            return (ObjectNode) attempts.get(i);
        }

        Input input() {
            return JSON.convertValue(root, Input.class);
        }

        Assessment check() {
            return MODULE.assess(input(), null);
        }

        void fails(String key) {
            var r = check();
            assertFalse(r.passed());
            assertEquals(0d, r.metrics().get(key));
            assertFalse(r.findings().isEmpty());
        }

        void stop(String status) {
            plan.put("outcome", status).put("requireRecovery", false);
            trace.put("outcome", status);
            points.remove(3);
            attempts.remove(3);
            task(2).put("result", status);
        }

        void local() {
            root.putNull("trace").put("flowId", ID.toString());
            plan.remove(List.of("maxRetries", "requireRecovery"));
            for (var s : path) ((ObjectNode) s).remove("input");
        }
    }

    @Test
    void publishedExampleAndOutOfOrderSiblingsMatch() throws IOException {
        var input =
                JSON.readValue(
                        Files.readString(Path.of("../docs/verification/42-example.json")),
                        MODULE.inputType());
        assertEquals(MODULE.example(), input);
        var result = MODULE.assess(input, null);
        assertTrue(result.passed());
        assertEquals(10, result.metrics().size());
        var detail = JSON.valueToTree(result.detail());
        assertEquals(1, detail.get("retries").intValue());
        assertEquals(1, detail.get("restored").intValue());
        var f = new Fixture();
        f.attempts.add(f.attempts.remove(2));
        assertTrue(f.check().passed());
    }

    @ParameterizedTest
    @CsvSource({
        "VERSION,流程版本",
        "END,终态",
        "SWAP,执行路径",
        "ROUTE,执行路径",
        "EXTRA,执行路径",
        "MISSING,任务槽位",
        "WRONG,任务槽位",
        "UNPLANNED,任务槽位",
        "MOVED,任务槽位",
        "UNMERGED,汇聚完整",
        "UNAUTHORIZED,人工节点",
        "NO_RESUME,人工节点",
        "WITNESS,人工节点",
        "STALE,交接一致",
        "OUT,交接一致",
        "ALIAS,交接一致",
        "HANDOFF,交接一致",
        "ARTIFACT,交接一致",
        "LEAK,交接一致",
        "EARLY,审批与汇聚时序",
        "LATE,审批与汇聚时序",
        "OVERLAP,审批与汇聚时序",
        "AFTER,审批与汇聚时序",
        "SUCCESS_RETRY,重试约束",
        "CANCEL_RETRY,重试约束",
        "GAP,重试约束",
        "EXCESS,重试约束",
        "SLOT_REPEAT,重试约束",
        "STALE_RESTORE,恢复证据",
        "NO_RESTORE,恢复证据",
        "EARLY_RESTORE,恢复证据"
    })
    void failsByEvidence(String fault, String key) {
        variant(fault).fails(key);
    }

    static Fixture variant(String fault) {
        Fixture f = new Fixture();
        switch (fault) {
            case "OK" -> {}
            case "VERSION" -> f.trace.put("ref", "repair@2");
            case "END" -> f.trace.put("outcome", "FAILED");
            case "SWAP" -> f.points.insert(1, f.points.remove(2));
            case "ROUTE" -> f.point(0).put("next", "save");
            case "EXTRA" -> f.points.add(f.point(3).deepCopy());
            case "MISSING" -> f.attempts.remove(0);
            case "WRONG" -> f.task(0).put("agent", "other");
            case "UNPLANNED" -> f.attempts.add(f.task(1).deepCopy().put("node", "other"));
            case "MOVED" -> f.task(0).put("slot", 2);
            case "UNMERGED" -> f.task(0).put("result", "FAILED").putNull("output");
            case "UNAUTHORIZED" -> f.point(1).put("witnessed", false);
            case "NO_RESUME" -> f.point(2).putNull("witnessed");
            case "WITNESS" -> f.point(3).put("witnessed", true);
            case "STALE" -> f.task(3).put("input", "joined");
            case "OUT" -> f.point(0).putArray("merged").add("alarm-ok").add("line-ok");
            case "ALIAS" -> f.point(2).put("output", "joined");
            case "HANDOFF" -> f.point(1).put("input", "other");
            case "ARTIFACT" -> f.task(1).putNull("output");
            case "LEAK" -> f.task(2).put("output", "partial");
            case "EARLY" -> f.task(2).put("started", 5);
            case "LATE" -> f.task(0).put("ended", 5);
            case "OVERLAP" -> f.task(3).put("started", 9);
            case "AFTER" -> f.trace.put("stopAt", 13);
            case "SUCCESS_RETRY" -> f.task(2).put("result", "COMPLETED").put("output", "prior");
            case "CANCEL_RETRY" -> f.task(2).put("result", "CANCELLED");
            case "GAP" -> f.task(3).put("attempt", 3);
            case "EXCESS" -> f.plan.put("requireRecovery", false).put("maxRetries", 0);
            case "SLOT_REPEAT" -> f.attempts.add(f.task(0).deepCopy());
            case "STALE_RESTORE" -> f.task(3).put("restoredFrom", "review");
            case "NO_RESTORE" -> f.task(3).putNull("restoredFrom");
            case "EARLY_RESTORE" -> f.task(0).put("restoredFrom", "save");
            default -> throw new AssertionError();
        }
        return f;
    }

    @Test
    void conditionalRouteAndNamedInputs() {
        var f = new Fixture();
        f.step(1).put("kind", "ROUTE");
        f.point(1).put("kind", "ROUTE").put("witnessed", false);
        f.step(2).put("input", "inspect");
        f.point(2).put("input", "joined");
        assertTrue(f.check().passed());
        f.point(1).put("next", "END");
        f.fails("执行路径");
    }

    @ParameterizedTest
    @ValueSource(strings = {"CANCELLED", "FAILED"})
    void terminationBlocksPostStopWork(String end) {
        var f = new Fixture();
        f.stop(end);
        assertTrue(f.check().passed());
        f.attempts.add(new Fixture().task(3));
        f.fails("停止边界");
        f = new Fixture();
        f.stop(end);
        f.points.add(new Fixture().point(3));
        f.fails("停止边界");
        f = new Fixture();
        f.stop(end);
        f.task(2).put("ended", 16);
        f.fails("审批与汇聚时序");
    }

    @Test
    void rejectedApprovalStopsAtEnd() {
        var f = new Fixture();
        f.plan.put("outcome", "REJECTED").put("requireRecovery", false);
        f.trace.put("outcome", "REJECTED");
        for (var array : List.of(f.points, f.attempts, f.path)) {
            array.remove(3);
            array.remove(2);
        }
        f.point(1).put("next", "END");
        assertTrue(f.check().passed());
        f.point(1).put("witnessed", false);
        f.fails("人工节点");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "BOTH",
                "NEITHER",
                "EMPTY",
                "LOOP",
                "INPUT",
                "SLOTS",
                "JOBS",
                "RETRIES",
                "POLICY",
                "CAP",
                "TIME",
                "SENSITIVE",
                "NULL",
                "BAD_END",
                "MISSING",
                "REQUIRED"
            })
    void malformedInputIsRejected(String mutation) {
        var f = new Fixture();
        switch (mutation) {
            case "BOTH" -> f.root.put("flowId", ID.toString());
            case "NEITHER" -> f.root.remove("trace");
            case "EMPTY" -> f.path.removeAll();
            case "LOOP" -> f.step(1).put("id", "inspect");
            case "INPUT" -> f.step(0).put("input", "review");
            case "SLOTS" -> f.step(1).putArray("agents").add("bad");
            case "JOBS" -> f.step(0).putArray("agents").add("single");
            case "RETRIES" -> f.plan.put("maxRetries", 4);
            case "POLICY" -> f.plan.put("maxRetries", 0);
            case "CAP" -> {
                while (f.attempts.size() < 65) f.attempts.add(f.task(0));
            }
            case "TIME" -> f.point(0).putNull("at");
            case "SENSITIVE" -> f.task(0).put("input", "private value");
            case "NULL" -> f.points.addNull();
            case "BAD_END" -> f.plan.put("outcome", "REJECTED");
            case "MISSING" -> f.root.remove("plan");
            case "REQUIRED" -> f.plan.remove("requireRecovery");
        }
        var ex = assertThrows(Fault.class, f::check);
        assertEquals(400, ex.status);
        assertFalse(ex.getMessage().contains("private value"));
    }

    private static WorkflowsPort.View localView(String reviewer, String cursor) {
        var stages =
                List.of(
                        new WorkflowsPort.Stage("inspect", "PARALLEL", "review", null, null, false),
                        new WorkflowsPort.Stage(
                                "review", "APPROVAL", "save", reviewer, "private-note", false),
                        new WorkflowsPort.Stage("save", "CHECKPOINT", "report", "user", null, false),
                        new WorkflowsPort.Stage("report", "AGENT", "END", null, null, false));
        var tasks =
                List.of(
                        new WorkflowsPort.Task(
                                UUID.randomUUID(), "inspect", 1, "alarm", "completed", null, 3, 1),
                        new WorkflowsPort.Task(
                                UUID.randomUUID(), "inspect", 0, "line", "completed", null, 3, 1),
                        new WorkflowsPort.Task(
                                UUID.randomUUID(),
                                "report",
                                0,
                                "summary",
                                "completed",
                                null,
                                3,
                                1));
        return new WorkflowsPort.View(
                new WorkflowsPort.Brief(ID, "repair@3", "COMPLETED", cursor, 8, null, null, null, null),
                stages,
                tasks,
                "private-value",
                "private-prompt");
    }

    @Test
    void onlyAuthorizedReadIsInvokedAndMissingDetailCannotPass() throws Exception {
        var service = mock(WorkflowsPort.class);
        when(service.read(ACTOR, ID)).thenReturn(localView("other", "END"));
        var m = new FlowModule(service);
        var f = new Fixture();
        f.root.putNull("trace").put("flowId", ID.toString());
        assertEquals(0d, m.assess(f.input(), CONTEXT).metrics().get("过程证据"));
        f.local();
        var result = m.assess(f.input(), CONTEXT);
        assertTrue(result.passed());
        assertEquals(6, result.metrics().size());
        assertFalse(result.metrics().containsKey("交接一致"));
        var safe = JSON.writeValueAsString(result);
        assertFalse(safe.contains("private"));
        assertFalse(safe.contains("other"));
        assertFalse(safe.contains(ID.toString()));
        verify(service, times(2)).read(ACTOR, ID);
        verifyNoMoreInteractions(service);
    }

    @Test
    void selfApprovalAndWrongCursorFail() {
        var service = mock(WorkflowsPort.class);
        when(service.read(ACTOR, ID))
                .thenReturn(localView("user", "END"))
                .thenReturn(localView("other", "report"));
        var m = new FlowModule(service);
        var f = new Fixture();
        f.local();
        assertEquals(0d, m.assess(f.input(), CONTEXT).metrics().get("人工节点"));
        assertEquals(0d, m.assess(f.input(), CONTEXT).metrics().get("执行路径"));
    }

    @Test
    void absentUsersAndUnavailableRunsStayUnavailable() {
        var service = mock(WorkflowsPort.class);
        when(service.read(ACTOR, ID)).thenThrow(Fault.missing());
        var m = new FlowModule(service);
        var f = new Fixture();
        f.local();
        assertEquals(403, assertThrows(Fault.class, () -> m.assess(f.input(), null)).status);
        assertEquals(404, assertThrows(Fault.class, () -> m.assess(f.input(), CONTEXT)).status);
        verify(service).read(ACTOR, ID);
        verifyNoMoreInteractions(service);
    }

    @Test
    void checkpointWithoutResumeIsNotRecovery() {
        var f = variant("NO_RESUME");
        f.fails("恢复证据");
        f = variant("OVERLAP");
        f.fails("恢复证据");
    }

    @Test
    void cancellationOfInitialHumanNodeNeedsActualCursor() {
        var f = new Fixture();
        f.stop("CANCELLED");
        f.path.removeAll();
        f.points.removeAll();
        f.attempts.removeAll();
        f.path.addObject()
                .put("id", "approve")
                .put("kind", "APPROVAL")
                .put("input", "input")
                .putArray("agents");
        assertEquals(400, assertThrows(Fault.class, f::check).status);
    }

    @Test
    void ordinaryRetryWithoutRestoreIsOptionalByPlan() {
        var f = variant("NO_RESTORE");
        f.plan.put("requireRecovery", false);
        assertTrue(f.check().passed());
    }
}
