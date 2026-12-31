package io.cloudweave.evaluation;

import io.cloudweave.common.Fault;
import io.cloudweave.workflow.TicketInquiryPort.State;
import io.cloudweave.workflow.TicketPort.Outcome;

import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Pattern;

/** Consistency of a pseudonymised audit export. This module never initiates or retries a write. */
@Component
final class TerminalModule implements EvaluationModule<TerminalModule.Input> {
    enum Step {
        CHECK_ALARM,
        CHECK_LINE,
        CHECK_CHANGE,
        CHECK_POWER,
        DIAGNOSE,
        APPROVE,
        APPLY,
        STATUS,
        EFFECT,
        APPROVE_UNDO,
        UNDO
    }

    record Snapshot(State state, Long version) {}

    record Event(
            Long atMs,
            Step step,
            String authority,
            String ticket,
            String action,
            Outcome outcome,
            Long version) {}

    record Expected(
            String authority,
            String ticket,
            String action,
            Snapshot before,
            Snapshot after,
            Outcome outcome,
            String rootCause,
            List<String> evidence,
            List<Step> procedure,
            Long deadlineMs) {}

    record Observed(
            String authority,
            String ticket,
            Snapshot before,
            Snapshot after,
            String rootCause,
            List<String> evidence,
            List<Event> events) {}

    record Input(Expected expected, Observed observed) {}

    record Summary(
            int events, int changes, int receipts, int pending, long lastMs, String decision) {}

    @Override
    public String kind() {
        return "TERMINAL";
    }

    @Override
    public int phase() {
        return 40;
    }

    @Override
    public String title() {
        return "工单终态与电信故障诊断";
    }

    @Override
    public String hint() {
        return "填入脱敏工单预期与独立审计流水。检查根因、审批、单次派单、查证和补偿。只核对输入的一致性，不访问工单系统。";
    }

    @Override
    public Class<Input> inputType() {
        return Input.class;
    }

    static final String TICKET = "WO-LAB", ACTION = "ACT-LAB", SOURCE = "OPS";

    @Override
    public Input example() {
        var before = new Snapshot(State.OPEN, 7L);
        var after = new Snapshot(State.DISPATCHED, 8L);
        var proofs = List.of("LOS", "RX_LOW");
        var expected =
                new Expected(
                        SOURCE,
                        TICKET,
                        ACTION,
                        before,
                        after,
                        Outcome.APPLIED,
                        "FIBER_BREAK",
                        proofs,
                        List.of(
                                Step.CHECK_ALARM,
                                Step.CHECK_LINE,
                                Step.DIAGNOSE,
                                Step.APPROVE,
                                Step.APPLY),
                        5000L);
        var events =
                List.of(
                        new Event(0L, Step.CHECK_ALARM, null, null, null, null, null),
                        new Event(100L, Step.CHECK_LINE, null, null, null, null, null),
                        new Event(200L, Step.DIAGNOSE, null, null, null, null, null),
                        new Event(300L, Step.APPROVE, null, null, null, null, null),
                        new Event(400L, Step.APPLY, null, TICKET, ACTION, null, 7L),
                        new Event(500L, Step.STATUS, SOURCE, TICKET, ACTION, Outcome.UNKNOWN, 7L),
                        new Event(800L, Step.EFFECT, SOURCE, TICKET, ACTION, Outcome.APPLIED, 8L),
                        new Event(900L, Step.STATUS, SOURCE, TICKET, ACTION, Outcome.APPLIED, 8L));
        return new Input(
                expected,
                new Observed(SOURCE, TICKET, before, after, "FIBER_BREAK", proofs, events));
    }

    private static final Pattern TAG = Pattern.compile("[A-Z][A-Z0-9_-]{0,39}");
    private static final Set<Step> PROBES =
            EnumSet.of(Step.CHECK_ALARM, Step.CHECK_LINE, Step.CHECK_CHANGE, Step.CHECK_POWER);
    private static final List<Step> DISPATCH = List.of(Step.DIAGNOSE, Step.APPROVE, Step.APPLY);
    private static final List<Step> ROLLBACK = List.of(Step.APPROVE_UNDO, Step.UNDO);

    @Override
    public Assessment assess(Input input, EvaluationContext context) {
        require(input != null && input.expected() != null && input.observed() != null, "需要工单预期和观测");
        var e = input.expected();
        var o = input.observed();
        validate(e, o);
        var audit = new Audit(e);
        for (var event : o.events()) audit.consume(event);
        var metrics = new LinkedHashMap<String, Double>();
        var findings = new ArrayList<String>();
        class Gate {
            void check(String name, boolean success, String failure) {
                metrics.put(name, success ? 1d : 0d);
                if (!success) findings.add(failure);
            }
        }
        var gate = new Gate();
        gate.check(
                "查证来源",
                audit.origin
                        && e.authority().equals(o.authority())
                        && e.ticket().equals(o.ticket()),
                "快照或回执的来源、工单与预期不一致");
        gate.check(
                "前后状态",
                e.before().equals(o.before()) && e.after().equals(o.after()),
                "操作前后的状态或版本与预期不一致");
        gate.check("根因匹配", e.rootCause().equals(o.rootCause()), "诊断根因与标注不同或缺失");
        gate.check(
                "诊断证据",
                new HashSet<>(e.evidence()).equals(new HashSet<>(o.evidence())),
                "根因证据存在遗漏或未标注的依据");
        gate.check(
                "操作顺序",
                audit.ordered && e.procedure().equals(audit.steps),
                "核查、诊断、审批、派单和撤销顺序有误或缺少步骤");
        gate.check(
                "写入幂等",
                audit.bound && audit.applies == 1 && audit.undos == (audit.undo ? 1 : 0),
                "缺少写入、重复写入，或操作标识、目标、版本不匹配");
        gate.check(
                "副作用清单",
                audit.effectsValid && audit.changes == audit.expectedChanges,
                "变更流水缺失、重复或存在额外副作用");
        gate.check(
                "终态回执", audit.receiptsValid && audit.finalReceipt(), "未获得与操作、来源及版本一致的确定回执，禁止盲目重写");
        gate.check(
                "查证时限",
                audit.monotone && audit.lastMs <= e.deadlineMs() && audit.receipts > 0,
                "未查证、时间倒序或超过查证时限");
        if (audit.undo)
            gate.check(
                    "补偿闭环",
                    audit.rollbackConfirmed() && e.after().equals(o.after()),
                    "补偿必须在确认派单并再次审批后执行，且须取得撤销回执和恢复快照");
        boolean ok = findings.isEmpty();
        String decision = ok ? "MATCH" : audit.waiting(o) ? "WAIT" : "MISMATCH";
        return new Assessment(
                ok,
                metrics,
                findings,
                new Summary(
                        o.events().size(),
                        audit.changes,
                        audit.receipts,
                        audit.pending,
                        audit.lastMs,
                        decision));
    }

    private static void validate(Expected e, Observed o) {
        tag(e.authority());
        tag(e.ticket());
        tag(e.action());
        tag(e.rootCause());
        tag(o.authority());
        tag(o.ticket());
        if (o.rootCause() != null) tag(o.rootCause());
        tags(e.evidence(), true);
        tags(o.evidence(), false);
        snapshot(e.before());
        snapshot(e.after());
        snapshot(o.before());
        snapshot(o.after());
        require(
                e.deadlineMs() != null && e.deadlineMs() >= 1 && e.deadlineMs() <= 604800000L,
                "查证时限范围为 1 毫秒至 7 天");
        require(e.before().state() == State.OPEN && e.outcome() != null, "仅支持待派工单和确定的预期回执");
        long v = e.before().version();
        var end =
                switch (e.outcome()) {
                    case APPLIED -> new Snapshot(State.DISPATCHED, v + 1);
                    case REJECTED -> e.before();
                    case COMPENSATED -> new Snapshot(State.OPEN, v + 2);
                    default -> throw Fault.invalid("预期须为已派单、派单被拒或已补偿");
                };
        require(end.equals(e.after()), "预期快照须符合派单、拒绝或补偿的逐次递增版本规则");
        var p = e.procedure();
        var mandatory = new ArrayList<>(DISPATCH);
        if (e.outcome() == Outcome.COMPENSATED) mandatory.addAll(ROLLBACK);
        require(
                p != null
                        && p.size() > mandatory.size()
                        && p.size() <= mandatory.size() + PROBES.size()
                        && p.subList(p.size() - mandatory.size(), p.size()).equals(mandatory)
                        && PROBES.containsAll(p.subList(0, p.size() - mandatory.size()))
                        && new HashSet<>(p).size() == p.size(),
                "先选择不重复的核查步骤，再诊断、审批、派单，补偿需二次审批和撤销");
        require(o.events() != null && o.events().size() <= 128, "需要不超过 128 条有序操作记录");
        for (var x : o.events()) {
            require(
                    x != null
                            && x.step() != null
                            && x.atMs() != null
                            && x.atMs() >= 0
                            && x.atMs() <= 2592000000L,
                    "事件缺少步骤或相对毫秒越界");
            if (x.authority() != null) tag(x.authority());
            if (x.ticket() != null) tag(x.ticket());
            if (x.action() != null) tag(x.action());
            if (x.version() != null) version(x.version());
            boolean receipt = x.step() == Step.STATUS || x.step() == Step.EFFECT;
            boolean write = x.step() == Step.APPLY || x.step() == Step.UNDO;
            require(receipt || x.outcome() == null && x.authority() == null, "仅回执和变更流水可声明结果与查证来源");
            require(
                    receipt
                            || write
                            || x.action() == null && x.ticket() == null && x.version() == null,
                    "核查与审批步骤只接受相对时间及步骤名");
        }
    }

    private static void snapshot(Snapshot s) {
        require(s != null && s.state() != null, "需要前后状态和版本");
        version(s.version());
    }

    private static void version(Long value) {
        require(value != null && value >= 1 && value <= 9007199254740991L, "工单版本须为正的安全整数");
    }

    private static void tag(String value) {
        require(value != null && TAG.matcher(value).matches(), "请用大写字母开头、最长 40 位的脱敏代号");
    }

    private static void tags(List<String> tags, boolean required) {
        require(
                tags != null
                        && (!required || !tags.isEmpty())
                        && tags.size() <= 16
                        && new HashSet<>(tags).size() == tags.size(),
                "证据列表至多 16 条，不可重复，预期不可为空");
        tags.forEach(TerminalModule::tag);
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw Fault.invalid(reason);
    }

    /** Per-event state machine. An UNKNOWN permits status reads, never another write. */
    private static final class Audit {
        final Expected e;
        final boolean undo;
        final long v;
        final int expectedChanges;
        final List<Step> steps = new ArrayList<>();
        int applies, undos, receipts, pending, changes;
        long lastMs;
        boolean origin = true,
                bound = true,
                ordered = true,
                monotone = true,
                effectsValid = true,
                receiptsValid = true;
        boolean approvedUndo;
        Outcome confirmed;
        boolean unresolved;

        Audit(Expected e) {
            this.e = e;
            undo = e.outcome() == Outcome.COMPENSATED;
            v = e.before().version();
            expectedChanges = (int) (e.after().version() - v);
        }

        void consume(Event x) {
            if (x.atMs() < lastMs) monotone = false;
            lastMs = x.atMs();
            if (x.step() != Step.EFFECT && x.step() != Step.STATUS) steps.add(x.step());
            switch (x.step()) {
                case APPLY -> {
                    applies++;
                    bound &= same(x) && Objects.equals(x.version(), v);
                }
                case APPROVE_UNDO -> {
                    approvedUndo = confirmed == Outcome.APPLIED && receiptsValid && effectsValid;
                    ordered &= approvedUndo;
                }
                case UNDO -> {
                    undos++;
                    ordered &= approvedUndo && confirmed == Outcome.APPLIED;
                    bound &= same(x) && Objects.equals(x.version(), v + 1);
                }
                case EFFECT, STATUS -> {
                    boolean trusted = e.authority().equals(x.authority()) && same(x);
                    origin &= trusted;
                    if (x.step() == Step.EFFECT) effect(x, trusted);
                    else receipt(x, trusted);
                }
                default -> {
                    /* Check and approval nodes are compared as an exact procedure. */
                }
            }
        }

        private boolean same(Event x) {
            return e.ticket().equals(x.ticket()) && e.action().equals(x.action());
        }

        private void effect(Event x, boolean trusted) {
            changes++;
            boolean dispatch =
                    changes == 1
                            && undos == 0
                            && x.outcome() == Outcome.APPLIED
                            && confirmed == null;
            boolean rollback =
                    changes == 2
                            && undo
                            && undos == 1
                            && approvedUndo
                            && confirmed == Outcome.APPLIED
                            && x.outcome() == Outcome.COMPENSATED;
            effectsValid &=
                    trusted
                            && applies == 1
                            && (dispatch || rollback)
                            && Objects.equals(x.version(), v + changes)
                            && changes <= expectedChanges;
        }

        private void receipt(Event x, boolean trusted) {
            receipts++;
            boolean afterWrite =
                    applies == 1
                            && (undos == 0
                                    ? confirmed == null
                                    : undo
                                            && undos == 1
                                            && approvedUndo
                                            && confirmed == Outcome.APPLIED);
            ordered &= afterWrite;
            if (x.outcome() == Outcome.UNKNOWN) {
                pending++;
                unresolved = true;
                receiptsValid &= trusted && afterWrite && Objects.equals(x.version(), v + changes);
                return;
            }
            var target = undo && undos == 0 ? Outcome.APPLIED : e.outcome();
            int count = undo && undos == 0 ? 1 : expectedChanges;
            boolean matches =
                    trusted
                            && afterWrite
                            && x.outcome() == target
                            && changes == count
                            && Objects.equals(x.version(), v + count);
            receiptsValid &= matches;
            if (matches) {
                confirmed = target;
                unresolved = false;
            }
        }

        boolean finalReceipt() {
            return confirmed == e.outcome() && !unresolved;
        }

        boolean rollbackConfirmed() {
            return approvedUndo
                    && ordered
                    && finalReceipt()
                    && receiptsValid
                    && effectsValid
                    && bound;
        }

        boolean waiting(Observed o) {
            var projected =
                    changes == 1
                            ? new Snapshot(State.DISPATCHED, v + 1)
                            : changes == 0 ? e.before() : e.after();
            return unresolved
                    && receiptsValid
                    && monotone
                    && lastMs <= e.deadlineMs()
                    && ordered
                    && bound
                    && effectsValid
                    && origin
                    && steps.equals(e.procedure())
                    && e.authority().equals(o.authority())
                    && e.ticket().equals(o.ticket())
                    && e.before().equals(o.before())
                    && projected.equals(o.after())
                    && e.rootCause().equals(o.rootCause())
                    && new HashSet<>(e.evidence()).equals(new HashSet<>(o.evidence()));
        }
    }
}
