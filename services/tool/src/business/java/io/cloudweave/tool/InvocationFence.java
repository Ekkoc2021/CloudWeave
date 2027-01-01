package io.cloudweave.tool;

import io.cloudweave.tool.ApprovalPolicy.*;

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

    private final org.springframework.beans.factory.ObjectProvider<io.cloudweave.runtime.RunStorePort> runs;

    InvocationFence(InvocationStore store, JdbcTemplate db, Json json, Identities identities,
            org.springframework.beans.factory.ObjectProvider<io.cloudweave.runtime.RunStorePort> runs) {
        this.runs = runs;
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

    private record Snapshot(UUID ticket, boolean ticketCurrent, Mode mode) {}

    @Transactional
    public void beforeSend(UUID run, Target target, JsonNode args, Runnable checkLocalAccess) {
        var b = target.binding();
        var task = runs.getObject().executing(run);
        if (!task.project().equals(b.project())) throw Fault.forbidden();
        var agent = task.agentKey();
        store.lock(b.project(), agent, false);
        checkLocalAccess.run();
        long deployment = store.deployment(b.project(), agent);
        var current = db.queryForObject("""
                select t.id, t.revision=p.revision and t.deployment_version=?
                    and t.state='USED' and t.expires_at>clock_timestamp(),
                    coalesce((select rule->>'mode' from jsonb_array_elements(p.rules) rule
                            where rule->>'tool'=?),'AUTO')
                from (values (1)) as singleton(n)
                left join cw_invocation_policy p on p.project=? and p.agent_key=?
                left join cw_invocation t on t.project=? and t.run_id=?
                """, (rs, i) -> new Snapshot(rs.getObject(1, UUID.class), rs.getBoolean(2),
                        Mode.valueOf(rs.getString(3))),
                deployment, b.name(), task.project(), agent, task.project(), run);
        // Re-read the authoritative execution state after any policy lock wait.
        runs.getObject().executing(run);
        if (current.mode() == Mode.DENY) throw Fault.forbidden();
        // A live policy change must not downgrade a previously reviewed call to an automatic one.
        if (current.ticket() != null && !current.ticketCurrent()) throw Fault.conflict("审批绑定已经失效");
        if (current.mode() == Mode.AUTO) return;
        if (current.ticket() == null) throw new Fault(403, "TOOL_APPROVAL_REQUIRED", "当前工具需要独立审批");
        var ticket = store.get(b.project(), current.ticket());
        if (ticket.state() != State.USED
                || !ticket.agent().equals(agent)
                || !ticket.release().equals(task.releaseId())
                || !ticket.client().equals(task.client())
                || !ticket.requester().equals(task.user())) throw Fault.conflict("审批绑定已经失效");
        if (!ticket.claims().contains(Claim.of(json, target, args))) throw Fault.forbidden();
        var a =
                identities.resolve(
                        ticket.project(), ticket.client(), ticket.requester(), ticket.until());
        if (!a.canUse(ticket.agent())
                || !a.canCall(b.name(), args.path(b.parameter()).textValue())
                || !JointAccess.allows(a, b.name(), target.contract(), args))
            throw Fault.forbidden();
        requireQuorum(ticket);
        store.consume(a, ticket.id(), agent, b.name());
    }
}
