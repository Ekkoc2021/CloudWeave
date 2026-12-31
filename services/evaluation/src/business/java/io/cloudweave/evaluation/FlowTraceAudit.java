package io.cloudweave.evaluation;

import io.cloudweave.evaluation.FlowModule.*;
import io.cloudweave.workflow.FlowDefinition.Kind;

import java.util.*;

/**
 * One audit per request. Slot order fixes merge semantics while sibling completion order is free.
 */
final class FlowTraceAudit {
    private record Slot(String node, int index) {}

    private record Summary(
            String source,
            int points,
            int tasks,
            Integer retries,
            Integer restored,
            boolean detailed) {}

    private final Plan plan;
    private final Replay replay;
    private final boolean local;
    private final String cursor;
    private final Map<Slot, List<Attempt>> groups = new HashMap<>();
    private final Map<String, String> outputs = new HashMap<>(Map.of("input", "input"));
    private final Set<String> handles = new HashSet<>(Set.of("input"));
    private final Map<String, Double> metrics = new LinkedHashMap<>();
    private final List<String> findings = new ArrayList<>();
    private boolean route = true,
            witnessed = true,
            slots = true,
            barrier = true,
            times = true,
            handoff = true;
    private boolean retries = true, restore = true, halt = true;
    private int extraAttempts, restores, lastTick;
    private String checkpoint;

    FlowTraceAudit(Plan plan, Replay replay, boolean local, String cursor) {
        this.cursor = cursor;
        this.plan = plan;
        this.replay = replay;
        this.local = local;
    }

    Assessment assess() {
        for (var a : replay.attempts())
            groups.computeIfAbsent(new Slot(a.node(), a.slot()), k -> new ArrayList<>()).add(a);
        boolean stopped = plan.outcome() == End.FAILED || plan.outcome() == End.CANCELLED;
        int committed = plan.path().size() - (stopped ? 1 : 0);
        route =
                replay.points().size() == committed
                        && (!local
                                || (stopped ? plan.path().getLast().id() : "END").equals(cursor));
        for (int i = 0; i < plan.path().size(); i++) {
            var stage = plan.path().get(i);
            boolean shouldCommit = i < committed;
            var p = shouldCommit && i < replay.points().size() ? replay.points().get(i) : null;
            String next = i + 1 < plan.path().size() ? plan.path().get(i + 1).id() : "END";
            String source = local ? null : outputs.get(stage.input());
            if (!local && source == null) handoff = false;
            if (shouldCommit) {
                if (p == null) {
                    route = false;
                    barrier = false;
                    witnessed &= !review(stage);
                } else {
                    boolean same = p.id().equals(stage.id()) && p.kind() == stage.kind();
                    route &= same && next.equals(p.next());
                    witnessed &=
                            review(stage)
                                    ? same && Boolean.TRUE.equals(p.witnessed())
                                    : !Boolean.TRUE.equals(p.witnessed());
                }
            }
            var merged = new ArrayList<String>();
            boolean sawStop = false;
            for (int slot = 0; slot < stage.agents().size(); slot++) {
                var attempts = groups.remove(new Slot(stage.id(), slot));
                if (attempts == null) {
                    slots = false;
                    barrier = false;
                    continue;
                }
                Attempt last = inspect(stage.agents().get(slot), attempts, source, p);
                if (shouldCommit) {
                    barrier &= "COMPLETED".equals(last.result());
                } else {
                    sawStop |= plan.outcome().name().equals(last.result());
                    halt &=
                            "COMPLETED".equals(last.result())
                                    || "CANCELLED".equals(last.result())
                                    || plan.outcome() == End.FAILED
                                            && "FAILED".equals(last.result());
                }
                if (!local && "COMPLETED".equals(last.result())) merged.add(last.output());
            }
            if (!shouldCommit)
                halt &=
                        replay.points().size() == committed
                                && (stage.agents().isEmpty() || sawStop);
            if (!local && p != null) {
                times &= p.at() > lastTick && p.at() < replay.stopAt();
                handoff &=
                        Objects.equals(source, p.input())
                                && p.output() != null
                                && handles.add(p.output())
                                && merged.equals(p.merged());
                outputs.put(stage.id(), p.output());
                lastTick = p.at();
                checkpoint =
                        stage.kind() == Kind.CHECKPOINT
                                        && p.kind() == Kind.CHECKPOINT
                                        && stage.id().equals(p.id())
                                        && Boolean.TRUE.equals(p.witnessed())
                                        && next.equals(p.next())
                                ? stage.id()
                                : null;
            }
        }
        slots &= groups.isEmpty();
        check("流程版本", plan.ref().equals(replay.ref()), "流程标识或修订版本不匹配");
        check("终态", plan.outcome().name().equals(replay.outcome()), "实际终态不同或流程尚未结束");
        check("执行路径", route, "节点数量、种类、顺序或路由出口不匹配");
        check("人工节点", witnessed, "审批人独立性或检查点恢复凭证缺失，或出现意外人工动作");
        check("任务槽位", slots, "发现缺少、重复或计划外的任务槽，或子应用与预期不同");
        check("汇聚完整", barrier, "已提交节点缺少完成的分支");
        if (stopped) check("停止边界", halt && slots && route, "停止节点缺少取消或失败证据，或停止后仍产生新结果");
        if (local) {
            if (plan.maxRetries() != null
                    || plan.requireRecovery() != null
                    || plan.path().stream().anyMatch(s -> s.input() != null))
                check("过程证据", false, "本地视图不含交接、重试次数和恢复时间线，请提供完整轨迹或仅核对可见结构");
        } else {
            check("审批与汇聚时序", times, "前置节点未提交就启动任务、分支未结束就汇聚，或终止时间越界");
            check("交接一致", handoff, "输入来源、唯一输出代号或按槽位汇聚清单不一致");
            check("重试约束", retries, "仅失败任务可以按连续编号在限额内重试");
            check(
                    "恢复证据",
                    restore && (!plan.requireRecovery() || restores > 0),
                    "恢复点未提交、引用错误，或缺少要求的失败后恢复记录");
        }
        return new Assessment(
                findings.isEmpty(),
                metrics,
                findings,
                new Summary(
                        local ? "LOCAL_VIEW" : "REPLAY",
                        replay.points().size(),
                        replay.attempts().size(),
                        local ? null : extraAttempts,
                        local ? null : restores,
                        !local));
    }

    private static boolean review(Stage s) {
        return s.kind() == Kind.APPROVAL || s.kind() == Kind.CHECKPOINT;
    }

    private Attempt inspect(String agent, List<Attempt> attempts, String source, Point point) {
        slots &= attempts.stream().allMatch(a -> agent.equals(a.agent()));
        if (local) {
            slots &= attempts.size() == 1;
            return attempts.getLast();
        }
        attempts.sort(Comparator.comparingInt(Attempt::attempt));
        extraAttempts += attempts.size() - 1;
        retries &= attempts.size() <= 1 + plan.maxRetries();
        int previous = lastTick;
        for (int j = 0; j < attempts.size(); j++) {
            var a = attempts.get(j);
            boolean success = "COMPLETED".equals(a.result());
            times &=
                    previous < a.started()
                            && a.started() < a.ended()
                            && a.ended() < (point == null ? replay.stopAt() : point.at());
            previous = a.ended();
            handoff &=
                    Objects.equals(source, a.input())
                            && (success
                                    ? a.output() != null && handles.add(a.output())
                                    : a.output() == null);
            boolean retry = j > 0 && "FAILED".equals(attempts.get(j - 1).result());
            retries &= a.attempt() == j + 1 && (j == 0 || retry);
            if (a.restoredFrom() != null) {
                boolean valid =
                        retry
                                && checkpoint != null
                                && checkpoint.equals(a.restoredFrom())
                                && a.attempt() == j + 1
                                && a.started() > lastTick
                                && attempts.get(j - 1).ended() < a.started();
                restore &= valid;
                if (valid) restores++;
            }
        }
        return attempts.getLast();
    }

    private void check(String key, boolean success, String reason) {
        metrics.put(key, success ? 1d : 0d);
        if (!success) findings.add(reason);
    }
}
