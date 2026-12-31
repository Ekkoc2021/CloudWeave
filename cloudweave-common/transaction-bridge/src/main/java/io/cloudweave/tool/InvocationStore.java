package io.cloudweave.tool;

import static io.cloudweave.tool.Invocation.*;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.runtime.Run;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.*;
import java.time.Instant;
import java.util.*;

/** All mutating methods join the caller's transaction. Tenant and identity come from the caller. */
@Component
@io.cloudweave.cluster.RunsOn(io.cloudweave.cluster.NodeRoles.Role.OPERATIONS)
class InvocationStore {
    private final JdbcTemplate db;
    private final Json json;
    private final Audit audit;

    InvocationStore(JdbcTemplate db, Json json, Audit audit) {
        this.db = db;
        this.json = json;
        this.audit = audit;
    }

    private static Timestamp timestamp(Instant t) {
        return t == null ? null : Timestamp.from(t);
    }

    Policy policy(String project, String agent) {
        return db
                .query(
                        """
                        select revision,ttl_seconds,rules from cw_invocation_policy
                        where project=? and agent_key=?
                        """,
                        (rs, i) ->
                                new Policy(
                                        rs.getLong(1),
                                        rs.getInt(2),
                                        List.of(json.read(rs.getString(3), Rule[].class))),
                        project,
                        agent)
                .stream()
                .findFirst()
                .orElseGet(() -> new Policy(0, 900, List.of()));
    }

    void replace(Actor a, String agent, Change change) {
        // The send path holds the matching shared application lock, never a project-wide lock.
        db.queryForObject(
                "select revision from cw_agent where project=? and agent_key=? for update",
                Long.class,
                a.project(),
                agent);
        int updated =
                db.update(
                        """
insert into cw_invocation_policy(project,agent_key,revision,rules,ttl_seconds)
values(?,?,1,?::jsonb,?) on conflict(project,agent_key) do update
set revision=cw_invocation_policy.revision+1,rules=excluded.rules,
    ttl_seconds=excluded.ttl_seconds where cw_invocation_policy.revision=?
""",
                        a.project(),
                        agent,
                        json.write(change.rules()),
                        change.ttlSeconds(),
                        change.expectedRevision());
        if (updated != 1) throw Fault.conflict("工具调用策略已变化");
        db.update(
                """
insert into cw_invocation_policy_history(project,agent_key,revision,rules,ttl_seconds,changed_by)
select project,agent_key,revision,rules,ttl_seconds,? from cw_invocation_policy
where project=? and agent_key=?
""",
                a.user(),
                a.project(),
                agent);
        db.update(
                """
                update cw_invocation set state='INVALIDATED',version=version+1
                where project=? and agent_key=? and state in ('PENDING','APPROVED')
                and expires_at>clock_timestamp()
                """,
                a.project(),
                agent);
        audit.record(a, "tool.policy.changed", agent + "/" + (change.expectedRevision() + 1));
    }

    private static final String SELECT =
            """
select t.*,case
   when t.state in ('PENDING','APPROVED') and a.deployment_version<>t.deployment_version then 'INVALIDATED'
   when t.state in ('PENDING','APPROVED') and t.expires_at<=clock_timestamp() then 'EXPIRED'
   else t.state end as effective,
(select coalesce(jsonb_agg(jsonb_build_object(
    'client',v.client,'until',v.auth_until,'note',jsonb_build_object(
    'reviewer',v.reviewer,'action',v.action,'reason',v.reason,'createdAt',v.created_at))
    order by v.created_at,v.reviewer),'[]'::jsonb)
 from cw_invocation_vote v where v.id=t.id) as votes
from cw_invocation t join cw_agent a using(project,agent_key) where t.project=?
""";

    private Ticket map(ResultSet rs, int row) throws SQLException {
        var until = rs.getTimestamp("auth_until");
        return new Ticket(
                rs.getObject("id", UUID.class),
                rs.getString("project"),
                rs.getString("agent_key"),
                rs.getLong("version"),
                rs.getObject("release_id", UUID.class),
                rs.getString("client"),
                rs.getString("requester"),
                until == null ? null : until.toInstant(),
                rs.getString("input_hash"),
                rs.getLong("revision"),
                List.of(json.read(rs.getString("claims"), Claim[].class)),
                rs.getInt("required"),
                State.valueOf(rs.getString("effective")),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("expires_at").toInstant(),
                List.of(json.read(rs.getString("votes"), Vote[].class)));
    }

    Ticket get(String project, UUID id) {
        return db.query(SELECT + " and t.id=?", this::map, project, id).stream()
                .findFirst()
                .orElseThrow(Fault::missing);
    }

    Optional<Ticket> find(Actor a, String agent, String key) {
        return db
                .query(
                        SELECT
                                + " and t.agent_key=? and t.client=? and t.requester=? and"
                                + " t.idem_key=?",
                        this::map,
                        a.project(),
                        agent,
                        a.client(),
                        a.user(),
                        key)
                .stream()
                .findFirst();
    }

    List<Receipt> list(Actor a, boolean history) {
        // Filter permissions in SQL before the history cap. Pending requests are bounded per
        // project.
        var sql =
                SELECT
                        + """
 and (? or jsonb_exists(?::jsonb, t.agent_key))
 and (? or not exists (select from jsonb_array_elements(t.claims) as c
        where (c->>'joint')::boolean
        or not jsonb_exists(?::jsonb, (c->>'tool') || '/' || (c->>'object'))))
"""
                        + (history
                                ? " order by t.created_at desc,t.id desc limit 100"
                                : """
 and t.state='PENDING' and t.expires_at>statement_timestamp() and t.requester<>?
 and a.deployment_version=t.deployment_version
 and not exists (select from cw_invocation_vote v where v.id=t.id and v.reviewer=?)
 and (? or not exists (select from cw_invocation_vote v where v.id=t.id
        and v.action='APPROVE' and t.required=2 and not v.owner))
 order by t.expires_at,t.id
""");
        boolean owner = a.role() == MemberProfile.Role.OWNER;
        var rights = json.write(a.rights().objects());
        boolean allAgents = a.role() != MemberProfile.Role.REVIEWER;
        String agents = json.write(a.rights().agents());
        Object[] args =
                history
                        ? new Object[] {a.project(), allAgents, agents, owner, rights}
                        : new Object[] {
                            a.project(), allAgents, agents, owner, rights, a.user(), a.user(), owner
                        };
        return db.query(sql, this::map, args).stream().map(Ticket::receipt).toList();
    }

    Ticket insert(
            Actor a,
            String agent,
            UUID release,
            String key,
            Run.Input input,
            long revision,
            List<Claim> claims,
            int required,
            int ttl,
            int retention) {
        boolean full =
                Boolean.TRUE.equals(
                        db.queryForObject(
                                """
select count(*) >= 128 or count(*) filter(where requester=?) >= 8
from cw_invocation join cw_agent using(project,agent_key,deployment_version)
where project=? and state='PENDING' and expires_at>statement_timestamp()
""",
                                Boolean.class,
                                a.user(),
                                a.project()));
        if (full) throw new Fault(429, "TOOL_APPROVAL_LIMIT", "待审批申请已达上限");
        UUID id = UUID.randomUUID();
        int count =
                db.update(
                        """
insert into cw_invocation(id,project,agent_key,release_id,client,requester,
auth_until,idem_key,input_hash,revision,claims,required,deployment_version,expires_at,purge_at)
select ?,?,?,?,?,?,?,?,?,?,?::jsonb,?,a.deployment_version,
  statement_timestamp()+?*interval '1 second',
  statement_timestamp()+?*interval '1 second'+?*interval '1 minute'
from cw_agent a where a.project=? and a.agent_key=?
and not exists (select from cw_run where project=? and client=? and actor=?
and agent_key=? and idem_key=?) on conflict do nothing
""",
                        id,
                        a.project(),
                        agent,
                        release,
                        a.client(),
                        a.user(),
                        timestamp(a.validUntil()),
                        key,
                        fingerprint(json, id, input),
                        revision,
                        json.write(claims),
                        required,
                        ttl,
                        ttl,
                        retention,
                        a.project(),
                        agent,
                        a.project(),
                        a.client(),
                        a.user(),
                        agent,
                        key);
        if (count != 1) throw Fault.conflict("本次请求已提交，请使用新的幂等键");
        audit.record(a, "tool.approval.requested", agent + "/" + id);
        return get(a.project(), id);
    }

    void vote(Actor a, Ticket row, Decision d, State next) {
        if (db.update(
                        """
update cw_invocation set state=?, version=version+1 where project=? and id=?
and version=? and state='PENDING' and expires_at>clock_timestamp()
and exists(select from cw_agent a where a.project=cw_invocation.project
   and a.agent_key=cw_invocation.agent_key and a.deployment_version=cw_invocation.deployment_version)
""",
                        next.name(),
                        a.project(),
                        row.id(),
                        d.expectedVersion())
                != 1) throw Fault.conflict("审批已到期或状态已变化");
        db.update(
                """
                insert into cw_invocation_vote(id,reviewer,client,auth_until,owner,action,reason)
                values(?,?,?,?,?,?,?)
                """,
                row.id(),
                a.user(),
                a.client(),
                timestamp(a.validUntil()),
                a.role() == MemberProfile.Role.OWNER,
                d.action().name(),
                d.reason().strip());
        audit.record(
                a,
                "tool.approval." + d.action().name().toLowerCase(Locale.ROOT),
                row.id().toString());
    }

    void bind(Actor a, Ticket row, UUID run) {
        if (db.update(
                        """
update cw_invocation set state='USED',version=version+1,run_id=?
where project=? and id=? and version=? and state='APPROVED'
and expires_at>clock_timestamp()
and exists(select from cw_agent a where a.project=cw_invocation.project
   and a.agent_key=cw_invocation.agent_key and a.deployment_version=cw_invocation.deployment_version)
""",
                        run,
                        a.project(),
                        row.id(),
                        row.version())
                != 1) throw Fault.conflict("审批已到期或已使用");
        audit.record(a, "tool.approval.bound", row.id() + "/" + run);
    }

    void consume(Actor a, UUID ticket, String name) {
        if (db.update(
                        """
insert into cw_invocation_use(id,tool)
select t.id,? from cw_invocation t join cw_invocation_policy p using(project,agent_key,revision)
join cw_agent a using(project,agent_key,deployment_version)
where t.project=? and t.id=? and t.expires_at>clock_timestamp() and t.state='USED'
on conflict do nothing
""",
                        name,
                        a.project(),
                        ticket)
                != 1) throw Fault.conflict("本工具的单次批准已失效或已用完");
        audit.record(a, "tool.approval.consumed", ticket + "/" + name);
    }

    @Scheduled(fixedDelay = 60000)
    public void purge() {
        db.update(
                """
                delete from cw_invocation where id in (select t.id from cw_invocation t
                where purge_at<=clock_timestamp() and not exists
                 (select from cw_run r where r.id=t.run_id and r.status in ('queued','running'))
                order by purge_at limit 256 for update skip locked)
                """);
    }
}
