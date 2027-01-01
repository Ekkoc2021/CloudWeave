package io.cloudweave.workflow;

import io.cloudweave.common.*;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/** An acyclic plan. Parallel groups own their own barrier and never race to write the same key. */
public record FlowDefinition(
        @NotBlank @Size(max = 80) String name,
        @NotBlank String entry,
        @Min(5) @Max(604800) int timeoutSeconds,
        @Size(max = 240) String rationale,
        @NotEmpty @Size(max = 16) List<@NotNull @Valid Node> nodes) {
    public static final String END = "END";

    public enum Kind {
        AGENT,
        ROUTE,
        PARALLEL,
        APPROVAL,
        CHECKPOINT,
        FORMAT
    }

    public enum Operator {
        CONTAINS,
        EQUALS,
        PREFIX
    }

    public enum Merge {
        LINES,
        NUMBERED,
        UNIQUE
    }

    public enum Review {
        ADMIN,
        OWNER
    }

    public record Job(@NotBlank String agent, @Size(max = 800) String task) {}

    public enum Operation {
        EXPORT_REPORT,
        PAUSE_SCHEDULE,
        DISPATCH_TICKET
    }

    public record Effect(@NotNull Operation kind, String target, @Positive Long version) {}

    public static void authorize(io.cloudweave.identity.Actor actor, String key, Effect e) {
        if (e.kind() == Operation.DISPATCH_TICKET) {
            if (!actor.canCall("dispatch_ticket", e.target())) throw Fault.forbidden();
        } else if (e.kind() == Operation.PAUSE_SCHEDULE) actor.manage();
        else if (!actor.canCall("export_report", key)) throw Fault.forbidden();
    }

    public record Node(
            @NotBlank String id,
            @NotNull Kind kind,
            @NotBlank @Size(max = 80) String label,
            @NotBlank String input,
            @NotBlank String next,
            @Size(max = 5) List<@Valid @NotNull Job> jobs,
            Operator test,
            @Size(max = 200) String operand,
            String match,
            Merge merge,
            Review review,
            @Size(max = 800) String text,
            @Min(0) @Max(4096) int x,
            @Min(0) @Max(4096) int y,
            @Valid Effect effect) {
        public Node {
            if (jobs == null) jobs = List.of();
        }

        public boolean routes(String value) {
            return switch (test) {
                case CONTAINS -> value.contains(operand);
                case EQUALS -> value.equals(operand);
                case PREFIX -> value.startsWith(operand);
            };
        }

        List<String> successors() {
            return kind == Kind.ROUTE ? List.of(next, match) : List.of(next);
        }

        void check() {
            Json.key(id);
            if (effect != null) {
                if (kind != Kind.APPROVAL) throw Fault.invalid("动作只能绑定在审批节点");
                if (effect.kind() == Operation.DISPATCH_TICKET) {
                    if (!END.equals(next)
                            || review != Review.OWNER
                            || effect.target() == null
                            || !effect.target().matches("WO-[A-Z0-9-]{1,60}")
                            || effect.version() == null)
                        throw Fault.invalid("派单仅可在终点由负责人审核，须提供 WO- 工单号和版本");
                } else if (effect.kind() == Operation.PAUSE_SCHEDULE) {
                    if (review != Review.OWNER
                            || effect.target() == null
                            || effect.version() == null)
                        throw Fault.invalid("停用调度需要指定负责人审批、目标和精确版本");
                    Json.key(effect.target());
                } else if (effect.target() != null || effect.version() != null)
                    throw Fault.invalid("报告导出不能指定外部目标");
            }
            if (Set.of("input", "last", "entry").contains(id)) throw Fault.invalid("节点名为保留字");
            jobs.forEach(j -> Json.key(j.agent()));
            if (kind == Kind.AGENT && jobs.size() != 1
                    || kind == Kind.PARALLEL && (jobs.size() < 2 || merge == null)
                    || kind != Kind.AGENT && kind != Kind.PARALLEL && !jobs.isEmpty())
                throw Fault.invalid("请核对单节点、并行分支数和汇聚方式");
            if (kind == Kind.ROUTE
                    && (test == null
                            || operand == null
                            || operand.isBlank()
                            || match == null
                            || match.equals(next))) throw Fault.invalid("条件和默认出口必须明确且不同");
            if (kind == Kind.APPROVAL && review == null) throw Fault.invalid("审批须指定角色");
            if (kind == Kind.FORMAT && (text == null || !text.contains("{value}")))
                throw Fault.invalid("格式模板必须包含 {value}");
            if (kind != Kind.ROUTE && (test != null || match != null || operand != null)
                    || kind != Kind.PARALLEL && merge != null
                    || kind != Kind.APPROVAL && review != null
                    || kind != Kind.APPROVAL
                            && kind != Kind.FORMAT
                            && kind != Kind.CHECKPOINT
                            && text != null) throw Fault.invalid("节点包含不适用的参数");
        }
    }

    public Map<String, Node> index() {
        return nodes.stream().collect(Collectors.toMap(Node::id, Function.identity()));
    }

    public void check() {
        Set<String> keys = new HashSet<>();
        int jobs = 0;
        for (var n : nodes) {
            n.check();
            if (!keys.add(n.id)) throw Fault.invalid("节点标识重复");
            jobs += n.jobs.size();
            if (n.kind == Kind.PARALLEL && (rationale == null || rationale.isBlank()))
                throw Fault.invalid("请填写并行分工与独立性依据");
        }
        if (jobs == 0 || jobs > 8) throw Fault.invalid("一张图须包含 1 至 8 个应用任务");
        if (!keys.contains(entry)) throw Fault.invalid("缺少入口节点");
        Set<String> reached = new HashSet<>();
        walk(index(), entry, new HashSet<>(), reached, false);
        if (!reached.equals(keys)) throw Fault.invalid("存在不可达节点");
    }

    // A named input must be defined on every path reaching the node, not just on one incoming edge.
    private static void walk(
            Map<String, Node> map,
            String id,
            Set<String> path,
            Set<String> reached,
            boolean generated) {
        if (END.equals(id)) {
            if (!generated) throw Fault.invalid("每条路径至少执行一次应用");
            return;
        }
        var n = map.get(id);
        if (n == null || path.contains(id)) throw Fault.invalid("连线悬空或形成循环");
        if (!Set.of("last", "input").contains(n.input) && !path.contains(n.input))
            throw Fault.invalid("输入节点未在所有前置路径上赋值");
        reached.add(id);
        path.add(id);
        for (String next : n.successors())
            walk(map, next, path, reached, generated || !n.jobs.isEmpty());
        path.remove(id);
    }
}
