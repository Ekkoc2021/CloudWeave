package io.cloudweave.operations;

import static io.cloudweave.operations.DutyStore.Policy;
import static io.cloudweave.operations.InboxStore.Task;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.*;
import io.cloudweave.notification.DeliveryPolicy;
import io.cloudweave.notification.Notifications;
import io.cloudweave.tool.ToolApprovals;
import io.cloudweave.workflow.Workflows;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.function.Function;

@Service
class TaskNotices implements DeliveryPolicy {
    private final DutyStore duty;
    private final DutyDirectory users;
    private final ToolApprovals tools;
    private final Workflows flows;
    private final Notifications messages;
    private final InboxStore store;

    TaskNotices(
            DutyDirectory users,
            ToolApprovals tools,
            Workflows flows,
            Notifications messages,
            InboxStore store,
            DutyStore duty) {
        this.duty = duty;
        this.users = users;
        this.tools = tools;
        this.flows = flows;
        this.messages = messages;
        this.store = store;
    }

    interface Reviews {
        Set<String> pending(Actor actor);
        boolean eligible(String type, String project, String username, UUID task, boolean expired);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private Reviews remote;

    Set<String> reviews(Actor actor) {
        if (remote != null) return remote.pending(actor);
        Set<String> refs = new HashSet<>();
        if (actor.admin() || actor.role() == MemberProfile.Role.REVIEWER)
            tools.pendingIds(actor).forEach(id -> refs.add("TOOL:" + id));
        if (actor.admin())
            flows.reviews(actor).forEach(r -> refs.add("FLOW:" + r.execution().id()));
        return refs;
    }

    // Lookup is keyed by login username. The projected actor may instead identify a linked
    // legacy member, or carry a "u." prefix. Never derive a login from that business id.
    private boolean eligible(Task t, String username, Actor subject) {
        if (subject.user().equals(t.requester())) return false;
        try {
            if (remote != null && ("TOOL".equals(t.type()) || ("FLOW".equals(t.type()) && t.pending())))
                return remote.eligible(t.type(), subject.project(), username, t.id(), "EXPIRED".equals(t.state()));
            return switch (t.type()) {
                case "TOOL" ->
                        tools.eligibleForNotice(subject, t.id(), "EXPIRED".equals(t.state()));
                case "FLOW" ->
                        t.pending()
                                ? flows.eligibleForNotice(subject, t.id())
                                : subject.role() == MemberProfile.Role.OWNER;
                case "MCP" -> subject.role() == MemberProfile.Role.OWNER;
                default -> false;
            };
        } catch (Fault rejected) {
            if (rejected.status >= 500) throw rejected;
            return false;
        }
    }

    // Eligibility is never cached beyond a single project batch.
    Function<String, Optional<Actor>> batch(String project) {
        Map<String, Optional<Actor>> cache = new HashMap<>();
        return user ->
                user == null
                        ? Optional.empty()
                        : cache.computeIfAbsent(user, k -> users.lookup(project, k));
    }

    private Optional<Actor> resolve(
            Task t, Policy p, boolean escalation, Function<String, Optional<Actor>> lookup) {
        var primary = escalation ? p.backup() : p.primary();
        var alternate = escalation ? p.primary() : p.backup();
        return lookup.apply(primary)
                .filter(a -> eligible(t, primary, a))
                .or(() -> lookup.apply(alternate).filter(a -> eligible(t, alternate, a)));
    }

    @Override
    public boolean current(
            String project, String recipient, String kind, String ref, String dedup) {
        var roster = duty.load(project, false);
        var p = roster.policy();
        if (kind.equals("HANDOVER_REQUEST")) {
            var offer = roster.offer();
            return p.enabled()
                    && offer != null
                    && ref.equals("DUTY:" + offer.id())
                    && offer.until().isAfter(duty.now())
                    && users.lookup(project, offer.target())
                            .filter(a -> a.user().equals(recipient))
                            .isPresent();
        }
        if (!Set.of(
                        "NEW",
                        "REMINDER",
                        "ESCALATED",
                        "DUE_SOON",
                        "UNASSIGNED",
                        "SLA_BREACH",
                        "TIMEOUT_ESCALATED")
                .contains(kind)) return true;
        var task = store.find(project, ref, p.mcpSlaMinutes()).orElse(null);
        if (!p.enabled() || task == null || !dedup.startsWith(task.cycle() + ":")) return false;
        if (kind.equals("TIMEOUT_ESCALATED")) {
            return ("EXPIRED".equals(task.state())
                            || task.type().equals("MCP")
                                    && task.pending()
                                    && !task.deadline().isAfter(duty.now()))
                    && resolve(task, p, true, batch(project))
                            .filter(a -> recipient.equals(a.user()))
                            .isPresent();
        }
        if (!task.pending()) return false;
        if (kind.equals("SLA_BREACH"))
            return recipient.equals(task.requester()) && !task.deadline().isAfter(duty.now());
        var target = resolve(task, p, task.escalated(), batch(project));
        if (kind.equals("UNASSIGNED"))
            return target.isEmpty() && recipient.equals(task.requester());
        if (kind.equals("NEW") && task.warned() || kind.equals("DUE_SOON") && task.escalated())
            return false;
        return target.filter(a -> recipient.equals(a.user())).isPresent();
    }

    private boolean route(
            Task t,
            Policy p,
            String kind,
            boolean escalation,
            Function<String, Optional<Actor>> lookup) {
        var recipient = resolve(t, p, escalation, lookup);
        recipient.ifPresent(
                a ->
                        messages.send(
                                t.project(),
                                a.user(),
                                kind,
                                t.ref(),
                                t.cycle() + ":" + p.version() + ":" + t.reminders()));
        return recipient.isPresent();
    }

    void remind(Task task, Policy p, Instant now) {
        if (!task.pending() || !p.enabled()) throw Fault.conflict("申请已结束或未启用值班提醒");
        if (task.reminders() >= p.maxReminders()) throw Fault.conflict("已达到该申请催办上限");
        if (!task.canRemind(p, now)) throw new Fault(429, "REMINDER_COOLDOWN", "催办冷却中，请稍后重试");
        if (!route(task, p, "REMINDER", task.escalated(), batch(task.project())))
            throw Fault.conflict("没有符合审批条件的值班人，请联系项目所有者");
        store.remind(task);
    }

    void advance(Task t, Policy p, Instant now, Function<String, Optional<Actor>> lookup) {
        String result =
                switch (t.state()) {
                    case "PENDING" -> null;
                    case "APPROVED", "REJECTED", "EXPIRED" -> t.state();
                    default -> "CLOSED";
                };
        if (result != null) {
            messages.send(t.project(), t.requester(), result, t.ref(), t.cycle() + ":" + t.state());
            boolean expired = "EXPIRED".equals(result);
            boolean routed =
                    expired && !t.expired() && route(t, p, "TIMEOUT_ESCALATED", true, lookup);
            store.schedule(t, t.warned(), t.escalated() || routed, expired, null);
            return;
        }
        var warn = t.deadline().minusSeconds(p.warnSeconds());
        var escalate = t.deadline().minusSeconds(p.escalateSeconds());
        boolean late = !now.isBefore(escalate);
        boolean soon = !now.isBefore(warn);
        boolean elapsed = !now.isBefore(t.deadline());
        if (elapsed) {
            // Registration SLA is advisory. This task is still pending, unlike a hard tool expiry.
            messages.send(t.project(), t.requester(), "SLA_BREACH", t.ref(), t.cycle() + ":SLA");
            route(t, p, "TIMEOUT_ESCALATED", true, lookup);
            store.schedule(t, true, true, true, null);
            return;
        }
        // Collapse obsolete steps after a long worker outage. Never issue a business decision.
        String kind =
                late && !t.escalated()
                        ? "ESCALATED"
                        : soon && !t.warned() ? "DUE_SOON" : !t.notified() ? "NEW" : null;
        Instant next = late ? t.deadline() : soon ? escalate : warn;
        if (kind != null && !route(t, p, kind, late, lookup)) {
            // No eligible reviewer. Inform the requester without broadening the audience.
            messages.send(
                    t.project(),
                    t.requester(),
                    "UNASSIGNED",
                    t.ref(),
                    t.cycle() + ":" + p.version());
        }
        store.schedule(t, soon || t.warned(), late || t.escalated(), false, next);
    }
}
