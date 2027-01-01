package io.cloudweave.evaluation;

import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;
import io.cloudweave.identity.Actor;
import io.cloudweave.workflow.FlowDefinition.Kind;
import io.cloudweave.workflow.WorkflowsPort;

import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Pattern;

/** Compares one expected route with an audit trace or a caller-owned, read-only workflow view. */
@Component
final class FlowModule implements EvaluationModule<FlowModule.Input> {
    enum End {
        COMPLETED,
        CANCELLED,
        FAILED,
        REJECTED
    }

    record Stage(String id, Kind kind, List<String> agents, String input) {}

    record Plan(
            String ref,
            End outcome,
            List<Stage> path,
            Integer maxRetries,
            Boolean requireRecovery) {}

    record Point(
            String id,
            Kind kind,
            String next,
            Boolean witnessed,
            Integer at,
            String input,
            String output,
            List<String> merged) {}

    record Attempt(
            String node,
            Integer slot,
            String agent,
            Integer attempt,
            Integer started,
            Integer ended,
            String result,
            String input,
            String output,
            String restoredFrom) {}

    record Replay(
            String ref,
            String outcome,
            List<Point> points,
            List<Attempt> attempts,
            Integer stopAt) {}

    record Input(Plan plan, Replay trace, UUID flowId) {}

    private static final Pattern REF = Pattern.compile("[a-z][a-z0-9._-]{0,63}@[1-9][0-9]{0,17}");
    private final WorkflowsPort workflows;

    FlowModule(WorkflowsPort workflows) {
        this.workflows = workflows;
    }

    @Override
    public String kind() {
        return "FLOW";
    }

    @Override
    public int phase() {
        return 42;
    }

    @Override
    public String title() {
        return "多 Agent 协作与 Graph 工作流评测";
    }

    @Override
    public String hint() {
        return "按目标路径填写 plan。用 trace 验证交接、并行汇聚和恢复，或只填本人 flowId 读取已保存的节点与子任务。未采集的强制项不能通过。";
    }

    @Override
    public Class<Input> inputType() {
        return Input.class;
    }

    @Override
    public Input example() {
        var path =
                List.of(
                        new Stage("inspect", Kind.PARALLEL, List.of("line", "alarm"), "input"),
                        new Stage("review", Kind.APPROVAL, List.of(), "inspect"),
                        new Stage("save", Kind.CHECKPOINT, List.of(), "review"),
                        new Stage("report", Kind.AGENT, List.of("summary"), "save"));
        var points =
                List.of(
                        new Point(
                                "inspect",
                                Kind.PARALLEL,
                                "review",
                                false,
                                5,
                                "input",
                                "joined",
                                List.of("line-ok", "alarm-ok")),
                        new Point(
                                "review",
                                Kind.APPROVAL,
                                "save",
                                true,
                                6,
                                "joined",
                                "allowed",
                                List.of()),
                        new Point(
                                "save",
                                Kind.CHECKPOINT,
                                "report",
                                true,
                                7,
                                "allowed",
                                "saved",
                                List.of()),
                        new Point(
                                "report",
                                Kind.AGENT,
                                "END",
                                false,
                                13,
                                "saved",
                                "final",
                                List.of("draft")));
        var attempts =
                List.of(
                        new Attempt(
                                "inspect",
                                1,
                                "alarm",
                                1,
                                2,
                                3,
                                "COMPLETED",
                                "input",
                                "alarm-ok",
                                null),
                        new Attempt(
                                "inspect",
                                0,
                                "line",
                                1,
                                1,
                                4,
                                "COMPLETED",
                                "input",
                                "line-ok",
                                null),
                        new Attempt("report", 0, "summary", 1, 8, 9, "FAILED", "saved", null, null),
                        new Attempt(
                                "report",
                                0,
                                "summary",
                                2,
                                10,
                                12,
                                "COMPLETED",
                                "saved",
                                "draft",
                                "save"));
        return new Input(
                new Plan("repair@3", End.COMPLETED, path, 1, true),
                new Replay("repair@3", "COMPLETED", points, attempts, 14),
                null);
    }

    @Override
    public Assessment assess(Input input, EvaluationContext context) {
        check(
                input != null
                        && input.plan() != null
                        && (input.trace() == null) != (input.flowId() == null),
                "填写预期路径，再选择回放轨迹或本人工作流标识之一");
        boolean local = input.flowId() != null;
        validatePlan(input.plan(), local);
        Replay replay;
        String cursor = null;
        if (local) {
            if (context == null || context.actor() == null) throw Fault.forbidden();
            Actor actor = context.actor();
            var view = workflows.read(actor, input.flowId());
            replay = project(view, actor);
            cursor = view.execution().cursor();
        } else {
            replay = input.trace();
            validateReplay(replay);
        }
        return new FlowTraceAudit(input.plan(), replay, local, cursor).assess();
    }

    /**
     * Keep only structural observations. No prompt, result text, reviewer identity or failure body.
     */
    private static Replay project(WorkflowsPort.View view, Actor actor) {
        var points =
                view.points().stream()
                        .map(
                                p -> {
                                    var kind = Kind.valueOf(p.kind());
                                    boolean witnessed =
                                            p.reviewer() != null
                                                    && !p.reviewer().isBlank()
                                                    && switch (kind) {
                                                        case APPROVAL ->
                                                                !actor.user().equals(p.reviewer());
                                                        case CHECKPOINT ->
                                                                actor.user().equals(p.reviewer());
                                                        default -> true;
                                                    };
                                    return new Point(
                                            p.id(), kind, p.next(), witnessed, null, null, null,
                                            null);
                                })
                        .toList();
        var attempts =
                view.tasks().stream()
                        .map(
                                t ->
                                        new Attempt(
                                                t.node(),
                                                t.slot(),
                                                t.agent(),
                                                null,
                                                null,
                                                null,
                                                t.status().toUpperCase(Locale.ROOT),
                                                null,
                                                null,
                                                null))
                        .toList();
        var x = view.execution();
        return new Replay(x.ref(), x.status(), points, attempts, null);
    }

    private static void validatePlan(Plan p, boolean local) {
        check(
                p.ref() != null && REF.matcher(p.ref()).matches() && p.outcome() != null,
                "需要工作流版本和预期终态");
        check(
                p.path() != null && !p.path().isEmpty() && p.path().size() <= 16,
                "预期路径须包含 1 至 16 个节点");
        var seen = new HashSet<>(List.of("input"));
        int jobs = 0;
        for (var s : p.path()) {
            check(
                    s != null && s.kind() != null && s.agents() != null && s.agents().size() <= 5,
                    "需要节点类型和至多 5 个子应用");
            String id = Json.key(s.id());
            check(!seen.contains(id) && !Set.of("last", "entry").contains(id), "节点标识重复或使用保留字");
            if (!local || s.input() != null)
                check(s.input() != null && seen.contains(s.input()), "输入源须为 input 或此前的节点");
            seen.add(id);
            int n = s.agents().size();
            check(
                    switch (s.kind()) {
                        case AGENT -> n == 1;
                        case PARALLEL -> n >= 2;
                        default -> n == 0;
                    },
                    "任务数量与节点类型不匹配");
            s.agents().forEach(Json::key);
            jobs += n;
        }
        check(jobs <= 8 && (jobs > 0 || p.outcome() != End.COMPLETED), "完整路径须有子应用，且至多 8 个任务槽");
        check(
                p.outcome() != End.CANCELLED || local || p.path().size() > 1 || jobs > 0,
                "回放取消需要已提交的上游出口或被取消的任务槽");
        check(
                p.outcome() != End.REJECTED || p.path().getLast().kind() == Kind.APPROVAL,
                "预期拒绝的路径须止于审批节点");
        check(
                p.outcome() != End.FAILED || !p.path().getLast().agents().isEmpty(),
                "失败场景须以未提交的子应用节点结束");
        if (!local || p.maxRetries() != null)
            check(
                    p.maxRetries() != null && p.maxRetries() >= 0 && p.maxRetries() <= 3,
                    "每个任务槽的额外重试次数须为 0 至 3");
        if (!local) check(p.requireRecovery() != null, "回放须指定是否要求检查点恢复");
        if (Boolean.TRUE.equals(p.requireRecovery())) {
            boolean pair = false;
            for (int i = 1; i < p.path().size(); i++)
                pair |=
                        p.path().get(i - 1).kind() == Kind.CHECKPOINT
                                && !p.path().get(i).agents().isEmpty();
            check(pair && p.maxRetries() != null && p.maxRetries() > 0, "要求恢复时须有检查点后的子任务和正重试额度");
        }
    }

    private static void validateReplay(Replay r) {
        check(
                r.ref() != null
                        && REF.matcher(r.ref()).matches()
                        && r.outcome() != null
                        && r.outcome().matches("[A-Z_]{1,20}"),
                "观测需要版本号与大写终态代码");
        check(
                r.points() != null
                        && r.points().size() <= 32
                        && r.attempts() != null
                        && r.attempts().size() <= 64,
                "最多 32 个提交点和 64 次尝试");
        tick(r.stopAt());
        for (var p : r.points()) {
            check(
                    p != null && p.kind() != null && p.merged() != null && p.merged().size() <= 8,
                    "每个提交点须有类型及至多 8 项汇聚清单");
            Json.key(p.id());
            if (!"END".equals(p.next())) Json.key(p.next());
            tick(p.at());
            tag(p.input());
            tag(p.output());
            p.merged().forEach(Json::key);
        }
        for (var a : r.attempts()) {
            check(
                    a != null
                            && a.slot() != null
                            && a.slot() >= 0
                            && a.slot() < 8
                            && a.attempt() != null
                            && a.attempt() >= 1
                            && a.attempt() <= 64,
                    "尝试须提供合法槽位和次数");
            Json.key(a.node());
            Json.key(a.agent());
            check(
                    a.result() != null
                            && Set.of("COMPLETED", "FAILED", "CANCELLED").contains(a.result()),
                    "任务结果须为完成、失败或取消");
            tick(a.started());
            tick(a.ended());
            tag(a.input());
            tag(a.output());
            tag(a.restoredFrom());
        }
    }

    private static void tag(String s) {
        if (s != null) Json.key(s);
    }

    private static void tick(Integer n) {
        check(n != null && n >= 1 && n <= 1000000000, "逻辑时序须为 1 至十亿的整数");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw Fault.invalid(message);
    }
}
