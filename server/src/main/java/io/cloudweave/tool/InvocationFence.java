package io.cloudweave.tool;

import static io.cloudweave.tool.Invocation.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.tool.McpContracts.Target;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/** Last local commit before the transport. Never keep a transaction open during network IO. */
@Service
class InvocationFence {
    private final InvocationStore store;
    private final JdbcTemplate db;
    private final Json json;
    private final Identities identities;

    InvocationFence(InvocationStore store, JdbcTemplate db, Json json, Identities identities) {
        this.store = store;
        this.db = db;
        this.json = json;
        this.identities = identities;
    }

    boolean revalidateVotes(Ticket ticket) {
        boolean owner = false;
        for (var vote : ticket.votes()) {
            if (vote.note().action() != Action.APPROVE) throw Fault.forbidden();
            var reviewer =
                    identities.resolve(
                            ticket.project(), vote.client(), vote.note().reviewer(), vote.until());
            ticket.requireReviewer(reviewer);
            owner |= reviewer.role() == MemberProfile.Role.OWNER;
        }
        return owner;
    }

    void requireQuorum(Ticket ticket) {
        boolean owner = revalidateVotes(ticket);
        if (ticket.votes().size() != ticket.required() || ticket.required() == 2 && !owner)
            throw Fault.forbidden();
    }

    private record Snapshot(
            String agent,
            String client,
            String user,
            UUID release,
            UUID ticket,
            boolean ticketCurrent,
            Mode mode) {}

    @Transactional
    public void beforeSend(UUID run, Target target, JsonNode args, Runnable checkLocalAccess) {
        var b = target.binding();
        // Concurrent sends may share this lock. Policy replacement and traffic changes take
        // an exclusive lock on this same row. Read the policy after any wait, in a fresh statement.
        if (db.queryForList(
                        """
                        select a.agent_key from cw_run r join cw_agent a using(project,agent_key)
                        where r.project=? and r.id=? for share of a
                        """,
                        String.class,
                        b.project(),
                        run)
                .isEmpty()) throw Fault.missing();
        // Local identity, registration, skill and guard checks only. Transport happens on return.
        checkLocalAccess.run();
        var current =
                db
                        .query(
                                """
select r.agent_key,r.client,r.actor,r.release_id,t.id,
       t.revision=p.revision and t.deployment_version=a.deployment_version
         and t.state='USED' and t.expires_at>clock_timestamp(),
       coalesce((select rule->>'mode' from jsonb_array_elements(p.rules) rule
                 where rule->>'tool'=?),'AUTO')
from cw_run r join cw_agent a using(project,agent_key)
left join cw_invocation_policy p using(project,agent_key)
left join cw_invocation t on t.run_id=r.id
where r.project=? and r.id=? and r.status='running' and r.due_at>clock_timestamp()
  and cw_flow_active(r.flow_id)
""",
                                (rs, i) ->
                                        new Snapshot(
                                                rs.getString(1),
                                                rs.getString(2),
                                                rs.getString(3),
                                                rs.getObject(4, UUID.class),
                                                rs.getObject(5, UUID.class),
                                                rs.getBoolean(6),
                                                Mode.valueOf(rs.getString(7))),
                                b.name(),
                                b.project(),
                                run)
                        .stream()
                        .findFirst()
                        .orElseThrow(() -> Fault.conflict("任务已停止"));
        if (current.mode() == Mode.DENY) throw Fault.forbidden();
        // A live policy change must not downgrade a previously reviewed call to an automatic one.
        if (current.ticket() != null && !current.ticketCurrent()) throw Fault.conflict("审批绑定已经失效");
        if (current.mode() == Mode.AUTO) return;
        if (current.ticket() == null) throw new Fault(403, "TOOL_APPROVAL_REQUIRED", "当前工具需要独立审批");
        var ticket = store.get(b.project(), current.ticket());
        if (ticket.state() != State.USED
                || !ticket.agent().equals(current.agent())
                || !ticket.release().equals(current.release())
                || !ticket.client().equals(current.client())
                || !ticket.requester().equals(current.user())) throw Fault.conflict("审批绑定已经失效");
        if (!ticket.claims().contains(Claim.of(json, target, args))) throw Fault.forbidden();
        var a =
                identities.resolve(
                        ticket.project(), ticket.client(), ticket.requester(), ticket.until());
        if (!a.canUse(ticket.agent())
                || !a.canCall(b.name(), args.path(b.parameter()).textValue())
                || !JointAccess.allows(a, b.name(), target.contract(), args))
            throw Fault.forbidden();
        requireQuorum(ticket);
        store.consume(a, ticket.id(), b.name());
    }
}
