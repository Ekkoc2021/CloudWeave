package io.cloudweave.operations;

import static io.cloudweave.operations.DutyStore.*;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.identity.LocalDutyDirectory.Candidate;

import jakarta.validation.constraints.*;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.util.*;
import java.util.stream.Stream;

@Service
class DutyService {
    enum Action {
        OFFER,
        ACCEPT,
        CANCEL,
        DECLINE
    }

    record Change(
            @Min(1) long version,
            @NotNull Action action,
            @Size(max = 48) String target,
            @NotBlank @Size(max = 200) String reason) {}

    record View(
            boolean enabled,
            long version,
            String primary,
            String backup,
            String pending,
            Instant pendingUntil,
            String pendingReason,
            boolean canOffer,
            boolean canAccept,
            boolean canCancel) {}

    record Panel(View duty, List<Candidate> candidates, boolean canConfigure) {}

    private final Identities gate;
    private final DutyStore store;
    private final DutyLifecycle events;
    private final LocalDutyDirectory directory;
    private final Audit audit;

    DutyService(
            Identities gate,
            DutyStore store,
            DutyLifecycle events,
            LocalDutyDirectory directory,
            Audit audit) {
        this.gate = gate;
        this.store = store;
        this.events = events;
        this.directory = directory;
        this.audit = audit;
    }

    Panel panel(Actor actor, Roster row, Instant now) {
        var p = row.policy();
        boolean owner = actor.role() == MemberProfile.Role.OWNER;
        var user =
                actor.admin() || actor.role() == MemberProfile.Role.REVIEWER
                        ? directory.username(actor)
                        : null;
        boolean primary = user != null && user.equals(p.primary());
        var pending = row.offer() != null && row.offer().until().isAfter(now) ? row.offer() : null;
        boolean target = user != null && pending != null && user.equals(pending.target());
        boolean view = owner || primary || target || user != null && user.equals(p.backup());
        boolean canOffer = p.enabled() && pending == null && (owner || primary);
        return new Panel(
                new View(
                        p.enabled(),
                        p.version(),
                        view ? p.primary() : null,
                        view ? p.backup() : null,
                        view && pending != null ? pending.target() : null,
                        view && pending != null ? pending.until() : null,
                        view && pending != null ? pending.reason() : null,
                        canOffer,
                        target,
                        pending != null && (owner || primary)),
                owner || canOffer ? directory.candidates(actor.project()) : List.of(),
                owner);
    }

    @Transactional
    public Policy configure(Actor actor, Policy desired) {
        actor.own();
        desired.validate();
        String project = actor.project();
        var users =
                Stream.of(desired.primary(), desired.backup()).filter(Objects::nonNull).toList();
        directory.lockAccounts(users);
        var row = store.load(project, true);
        gate.fresh(actor);
        if (row.policy().version() != desired.version()) throw Fault.conflict("值班策略已变化");
        if (row.offer() != null && row.offer().until().isAfter(store.now()))
            throw Fault.conflict("请先处理正在进行的交接");
        users.forEach(u -> eligible(project, u));
        boolean reroute =
                !row.policy().enabled()
                        || !Objects.equals(desired.primary(), row.policy().primary())
                        || !Objects.equals(desired.backup(), row.policy().backup());
        store.save(
                project,
                desired,
                null,
                actor.user(),
                reroute ? "CONFIGURE" : "RETIME",
                "更新值班与提醒策略");
        audit.record(actor, "duty.configure", Long.toString(desired.version() + 1));
        return store.load(project, false).policy();
    }

    private Actor eligible(String project, String target) {
        return directory.lookup(project, target).orElseThrow(() -> Fault.conflict("该账号没有有效审批角色"));
    }

    @Transactional
    public void handover(Actor actor, Change change) {
        String project = actor.project();
        if (change.action() == Action.OFFER) {
            if (change.target() == null || change.target().isBlank()) throw Fault.invalid("请选择接班人");
        }
        // Account locks precede the roster lock, including a non-rostered owner's offer.
        var snapshot = store.load(project, false);
        var users =
                Stream.of(
                                directory.username(actor),
                                snapshot.policy().primary(),
                                snapshot.policy().backup(),
                                snapshot.offer() == null ? null : snapshot.offer().target(),
                                change.action() == Action.OFFER ? change.target() : null)
                        .filter(Objects::nonNull)
                        .toList();
        if (change.action() == Action.OFFER || change.action() == Action.ACCEPT) {
            directory.lockAccounts(users);
        }
        var row = store.load(project, true);
        gate.fresh(actor);
        var p = row.policy();
        if (!p.enabled() || p.version() != change.version()) throw Fault.conflict("值班策略已变更或未启用");
        var now = store.now();
        var auth = panel(actor, row, now).duty();
        Offer offer = row.offer();
        var reason = change.reason().strip();
        switch (change.action()) {
            case OFFER -> {
                if (!auth.canOffer()) throw Fault.forbidden();
                var recipient = eligible(project, change.target());
                if (change.target().equals(p.primary()) || recipient.user().equals(actor.user()))
                    throw Fault.invalid("交接必须由不同人员确认");
                offer =
                        new Offer(
                                UUID.randomUUID(),
                                change.target(),
                                now.plusSeconds(p.handoverMinutes() * 60L),
                                reason,
                                actor.user());
                store.save(project, p, offer, actor.user(), "OFFER", reason);
                events.notice(
                        project, offer.target(), "HANDOVER_REQUEST", offer.id(), p.version() + 1);
            }
            case ACCEPT, DECLINE, CANCEL -> {
                if (offer == null || !offer.until().isAfter(now))
                    throw Fault.conflict("交接请求不存在或已超时");
                if (change.action() == Action.CANCEL ? !auth.canCancel() : !auth.canAccept())
                    throw Fault.forbidden();
                boolean accepted = change.action() == Action.ACCEPT;
                var next = p;
                if (accepted) {
                    var recipient = eligible(project, offer.target());
                    if (offer.by().equals(recipient.user())
                            || !recipient.user().equals(actor.user())) throw Fault.forbidden();
                    String spare = offer.target().equals(p.backup()) ? p.primary() : p.backup();
                    next = p.withRoster(offer.target(), spare);
                }
                store.save(project, next, null, actor.user(), change.action().name(), reason);
                events.notice(
                        project,
                        change.action() == Action.CANCEL ? offer.target() : p.primary(),
                        accepted ? "HANDOVER_ACCEPTED" : "HANDOVER_CANCELLED",
                        offer.id(),
                        p.version() + 1);
            }
        }
        audit.record(
                actor,
                "duty." + change.action().name().toLowerCase(Locale.ROOT),
                offer.id().toString());
    }
}
