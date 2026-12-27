package io.cloudweave.workflow;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.production.*;
import io.cloudweave.workflow.TicketPort.*;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.sql.*;
import java.time.Instant;
import java.util.*;

/** Claim and finish in separate short transactions. A lost lease can only lead to a status read. */
@Service
public class TicketOutbox {
    enum State {
        READY,
        SENDING,
        VERIFY,
        APPLIED,
        UNDO_READY,
        UNDOING,
        VERIFY_UNDO,
        COMPENSATED,
        BLOCKED,
        MANUAL
    }

    record Attempt(
            UUID id,
            String project,
            String ticket,
            long expected,
            String destination,
            State state,
            int checks,
            long version) {
        boolean undo() {
            return state == State.UNDOING || state == State.VERIFY_UNDO;
        }

        Method method() {
            return switch (state) {
                case SENDING -> Method.APPLY;
                case UNDOING -> Method.UNDO;
                default -> Method.STATUS;
            };
        }
    }

    record Decision(@Positive long version, @NotBlank @Size(max = 300) String reason) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final TicketPort gateway;
    private final Identities access;
    private final Guard guard;
    private final Drain drain;
    private final Audit audit;
    private final boolean worker;

    TicketOutbox(
            JdbcTemplate db,
            TransactionTemplate tx,
            TicketPort gateway,
            Identities access,
            Guard guard,
            Drain drain,
            Audit audit,
            @Value("${cw.worker-enabled:true}") boolean worker) {
        this.db = db;
        this.tx = tx;
        this.gateway = gateway;
        this.access = access;
        this.guard = guard;
        this.drain = drain;
        this.audit = audit;
        this.worker = worker;
    }

    private static Timestamp time(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant until(ResultSet rs, String column) throws SQLException {
        var t = rs.getTimestamp(column);
        return t == null ? null : t.toInstant();
    }

    void enqueue(Actor reviewer, FlowStore.Row row, FlowDefinition.Node node) {
        var effect = node.effect();
        if (db.update(
                        """
insert into cw_dispatch(id,project,flow_id,node,ticket,expected,destination,reviewer,reviewer_client,reviewer_until,state,valid_until)
values(?,?,?,?,?,?,?,?,?,?,'READY',?) on conflict do nothing
""",
                        UUID.randomUUID(),
                        row.project(),
                        row.id(),
                        node.id(),
                        effect.target(),
                        effect.version(),
                        gateway.endpoint(row.project()),
                        reviewer.user(),
                        reviewer.client(),
                        time(reviewer.validUntil()),
                        time(row.due()))
                != 1) throw Fault.conflict("该工单版本已有派发记录");
    }

    private Attempt claim() {
        return db
                .query(
                        """
with next as (select id from cw_dispatch
where state in ('READY','SENDING','VERIFY','UNDO_READY','UNDOING','VERIFY_UNDO')
and due_at<=now() order by due_at limit 1 for update skip locked)
update cw_dispatch d set version=version+1,due_at=clock_timestamp()+interval '15 seconds',
state=case state when 'READY' then 'SENDING' when 'UNDO_READY' then 'UNDOING'
when 'SENDING' then 'VERIFY' when 'UNDOING' then 'VERIFY_UNDO' else state end
from next where d.id=next.id returning d.*
""",
                        (r, i) ->
                                new Attempt(
                                        r.getObject("id", UUID.class),
                                        r.getString("project"),
                                        r.getString("ticket"),
                                        r.getLong("expected"),
                                        r.getString("destination"),
                                        State.valueOf(r.getString("state")),
                                        r.getInt("checks"),
                                        r.getLong("version")))
                .stream()
                .findFirst()
                .orElse(null);
    }

    private boolean authorized(Attempt a) {
        try {
            if (!gateway.endpoint(a.project).equals(a.destination)) return false;
            guard.current(a.project).config().allow("dispatch_ticket");
            if (a.method() == Method.STATUS) return true;
            return Boolean.TRUE.equals(
                    db.query(
                            """
select d.*,w.client,w.actor,w.auth_until,w.erased_at is null and w.status='COMPLETED'
and cw_flow_visible(w.id) and d.valid_until>clock_timestamp()
and exists(select from cw_resource h where h.project=w.project and h.kind='WORKFLOW' and h.resource_key=w.flow_key and h.enabled) as live
from cw_dispatch d join cw_flow w on w.id=d.flow_id and w.project=d.project
where d.id=? and d.version=?
""",
                            rs -> {
                                if (!rs.next()) return false;
                                if (a.undo()) {
                                    access.resolve(
                                                    a.project,
                                                    rs.getString("undo_client"),
                                                    rs.getString("undo_by"),
                                                    until(rs, "undo_until"))
                                            .own();
                                    return true;
                                }
                                if (!rs.getBoolean("live")) return false;
                                access.resolve(
                                                a.project,
                                                rs.getString("reviewer_client"),
                                                rs.getString("reviewer"),
                                                until(rs, "reviewer_until"))
                                        .own();
                                return access.resolve(
                                                a.project,
                                                rs.getString("client"),
                                                rs.getString("actor"),
                                                until(rs, "auth_until"))
                                        .canCall("dispatch_ticket", a.ticket);
                            },
                            a.id,
                            a.version));
        } catch (Fault denied) {
            return false;
        }
    }

    static State resolve(Attempt a, Outcome result) {
        if (a.undo()) {
            if (result == Outcome.COMPENSATED) return State.COMPENSATED;
            if (result == Outcome.UNDO_REJECTED) return State.MANUAL;
        } else {
            if (result == Outcome.APPLIED) return State.APPLIED;
            if (result == Outcome.REJECTED) return State.BLOCKED;
        }
        if (a.method() == Method.STATUS && a.checks >= 3) return State.MANUAL;
        return a.undo() ? State.VERIFY_UNDO : State.VERIFY;
    }

    @Scheduled(fixedDelay = 600)
    public void tick() {
        if (!worker || !drain.acquire()) return;
        try {
            var a = tx.execute(s -> claim());
            if (a == null) return;
            boolean permitted = authorized(a);
            var result =
                    permitted
                            ? gateway.request(a.project, a.id, a.ticket, a.expected, a.method())
                            : Outcome.UNKNOWN;
            var next =
                    permitted
                            ? resolve(a, result)
                            : a.state == State.SENDING
                                    ? State.BLOCKED
                                    : a.state == State.UNDOING ? State.APPLIED : State.MANUAL;
            String detail = permitted ? a.method() + "_" + result : "POLICY_BLOCKED";
            tx.executeWithoutResult(
                    s -> {
                        if (db.update(
                                        """
update cw_dispatch set version=version+1,state=?,detail=?,checks=checks+?,
due_at=clock_timestamp()+?*interval '1 second' where id=? and version=?
""",
                                        next.name(),
                                        detail,
                                        a.method() == Method.STATUS ? 1 : 0,
                                        1 << Math.min(a.checks, 3),
                                        a.id,
                                        a.version)
                                == 1)
                            db.update(
                                    """
insert into cw_audit(project,client,actor,action,target) values(?,'outbox','system','ticket.transition',?)
""",
                                    a.project,
                                    a.id + "/" + next + "/" + detail);
                    });
        } finally {
            drain.release();
        }
    }

    List<Map<String, Object>> history(Actor a, UUID id) {
        a.own();
        access.fresh(a);
        return db.queryForList(
                """
select e.version,e.actor,e.operation,e.reason,e.created_at from cw_dispatch_decision e
join cw_dispatch d on d.id=e.dispatch_id where d.project=? and d.id=? order by e.version desc limit 100
""",
                a.project(),
                id);
    }

    List<Map<String, Object>> list(Actor a) {
        a.own();
        access.fresh(a);
        return db.queryForList(
                """
select id,flow_id,node,ticket,expected,state,version,checks,detail,reviewer,approvals_at,undo_by,reason
from cw_dispatch where project=? order by approvals_at desc limit 100
""",
                a.project());
    }

    @Transactional
    public void decide(Actor a, UUID id, Decision d, boolean undo) {
        a.own();
        access.fresh(a);
        guard.current(a.project()).config().allow("dispatch_ticket");
        guard.check(a, d.reason, null);
        int count =
                undo
                        ? db.update(
                                """
update cw_dispatch d set state='UNDO_READY',version=version+1,due_at=now(),checks=0,undo_by=?,undo_client=?,undo_until=?,reason=?
from cw_flow w where d.project=? and d.id=? and d.version=? and d.state='APPLIED' and d.flow_id=w.id and w.actor<>?
""",
                                a.user(),
                                a.client(),
                                time(a.validUntil()),
                                d.reason,
                                a.project(),
                                id,
                                d.version,
                                a.user())
                        : db.update(
                                """
update cw_dispatch set state=case when undo_by is null then 'VERIFY' else 'VERIFY_UNDO' end,
version=version+1,checks=0,due_at=now() where project=? and id=? and version=? and state='MANUAL'
""",
                                a.project(),
                                id,
                                d.version);
        if (count != 1) throw Fault.conflict("请核对工单状态、责任人或版本");
        db.update(
                """
insert into cw_dispatch_decision(dispatch_id,version,actor,operation,reason) values(?,?,?,?,?)
""",
                id,
                d.version,
                a.user(),
                undo ? "COMPENSATE" : "VERIFY",
                d.reason);
        audit.record(a, undo ? "ticket.compensate" : "ticket.verify", id.toString());
    }
}

@RestController
@RequestMapping("/admin/dispatches")
record TicketApi(TicketOutbox tickets) {
    @GetMapping
    List<Map<String, Object>> list(@Caller Actor a) {
        return tickets.list(a);
    }

    @GetMapping("/{id}/decisions")
    List<Map<String, Object>> history(@Caller Actor a, @PathVariable UUID id) {
        return tickets.history(a, id);
    }

    @PostMapping("/{id}/compensate")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    void compensate(
            @Caller Actor a, @PathVariable UUID id, @RequestBody @Valid TicketOutbox.Decision d) {
        tickets.decide(a, id, d, true);
    }

    @PostMapping("/{id}/verify")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    void verify(
            @Caller Actor a, @PathVariable UUID id, @RequestBody @Valid TicketOutbox.Decision d) {
        tickets.decide(a, id, d, false);
    }
}
