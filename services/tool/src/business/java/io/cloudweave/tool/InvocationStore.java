package io.cloudweave.tool;

import io.cloudweave.tool.ApprovalPolicy.*;

import static io.cloudweave.tool.Invocation.*;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.runtime.Run;
import io.cloudweave.runtime.ToolRunsPort;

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

    private final GrantCatalog catalog;
    private final ToolRunsPort runs;

    InvocationStore(JdbcTemplate db, Json json, Audit audit, GrantCatalog catalog, ToolRunsPort runs) {
        this.catalog = catalog;
        this.runs = runs;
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
        lock(a.project(), agent, true);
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

    void lockProject(String project) {
        // Advisory locks span schemas in one PostgreSQL database. A synchronous Studio call
        // may already hold cw.project.<id> on a different connection.
        db.query("select pg_advisory_xact_lock(hashtextextended(?,0))",
                rs -> {}, "cw.tool.approval." + project);
    }

    void lock(String project, String agent, boolean exclusive) {
        String sql = exclusive
                ? "select pg_advisory_xact_lock(hashtextextended(?, 73))"
                : "select pg_advisory_xact_lock_shared(hashtextextended(?, 73))";
        db.queryForObject(sql, Object.class, project + "/" + agent);
    }

    long deployment(String project, String key) {
        var published = catalog.published(new GrantCatalog.Request(project, Set.of(key))).values().get(key);
        if (published == null) throw Fault.missing();
        return published.deployment();
    }

    // Query only app keys represented in this project. No grant or deployment cache across requests.
    private String versions(String project) {
        var keys = db.queryForList("""
                select distinct agent_key from cw_invocation
                where project=? and state in ('PENDING','APPROVED')
                """, String.class, project);
        var versions = new HashMap<String, Long>();
        for (int i = 0; i < keys.size(); i += 501) {
            var batch = Set.copyOf(keys.subList(i, Math.min(i + 501, keys.size())));
            catalog.published(new GrantCatalog.Request(project, batch)).values().forEach(
                    (key, release) -> versions.put(key, release.deployment()));
        }
        return json.write(versions);
    }

    private static final String SELECT =
            """
select t.*,case
   when t.state in ('PENDING','APPROVED') and (?::jsonb->>t.agent_key)::bigint is distinct from t.deployment_version then 'INVALIDATED'
   when t.state in ('PENDING','APPROVED') and t.expires_at<=clock_timestamp() then 'EXPIRED'
   else t.state end as effective,
(select coalesce(jsonb_agg(jsonb_build_object(
    'client',v.client,'until',v.auth_until,'note',jsonb_build_object(
    'reviewer',v.reviewer,'action',v.action,'reason',v.reason,'createdAt',v.created_at))
    order by v.created_at,v.reviewer),'[]'::jsonb)
 from cw_invocation_vote v where v.id=t.id) as votes
from cw_invocation t where t.project=?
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
        return db.query(SELECT + " and t.id=?", this::map, versions(project), project, id).stream()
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
                        versions(a.project()),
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
 and (?::jsonb->>t.agent_key)::bigint=t.deployment_version
 and not exists (select from cw_invocation_vote v where v.id=t.id and v.reviewer=?)
 and (? or not exists (select from cw_invocation_vote v where v.id=t.id
        and v.action='APPROVE' and t.required=2 and not v.owner))
 order by t.expires_at,t.id
""");
        boolean owner = a.role() == MemberProfile.Role.OWNER;
        var rights = json.write(a.rights().objects());
        boolean allAgents = a.role() != MemberProfile.Role.REVIEWER;
        String agents = json.write(a.rights().agents());
        String deployments = versions(a.project());
        Object[] args =
                history
                        ? new Object[] {deployments, a.project(), allAgents, agents, owner, rights}
                        : new Object[] {
                            deployments, a.project(), allAgents, agents, owner, rights, a.user(), deployments, a.user(), owner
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
        if (runs.submitted(a, agent, key)) throw Fault.conflict("Request already submitted");
        long deployment = deployment(a.project(), agent);
        boolean full =
                Boolean.TRUE.equals(
                        db.queryForObject(
                                """
select count(*) >= 128 or count(*) filter(where requester=?) >= 8
from cw_invocation where (?::jsonb->>agent_key)::bigint=deployment_version
and project=? and state='PENDING' and expires_at>statement_timestamp()
""",
                                Boolean.class,
                                a.user(),
                                versions(a.project()),
                                a.project()));
        if (full) throw new Fault(429, "TOOL_APPROVAL_LIMIT", "待审批申请已达上限");
        UUID id = UUID.randomUUID();
        int count =
                db.update(
                        """
insert into cw_invocation(id,project,agent_key,release_id,client,requester,
auth_until,idem_key,input_hash,revision,claims,required,deployment_version,expires_at,purge_at)
values(?,?,?,?,?,?,?,?,?,?,?::jsonb,?,?,
  statement_timestamp()+?*interval '1 second',
  statement_timestamp()+?*interval '1 second'+?*interval '1 minute'
) on conflict do nothing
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
                        deployment,
                        ttl,
                        ttl,
                        retention);
        if (count != 1) throw Fault.conflict("本次请求已提交，请使用新的幂等键");
        audit.record(a, "tool.approval.requested", agent + "/" + id);
        return get(a.project(), id);
    }

    void vote(Actor a, Ticket row, Decision d, State next) {
        if (db.update(
                        """
update cw_invocation set state=?, version=version+1 where project=? and id=?
and version=? and state='PENDING' and expires_at>clock_timestamp()
and deployment_version=?
""",
                        next.name(),
                        a.project(),
                        row.id(),
                        d.expectedVersion(), deployment(a.project(), row.agent()))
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
and deployment_version=?
""",
                        run,
                        a.project(),
                        row.id(),
                        row.version(), deployment(a.project(), row.agent()))
                != 1) throw Fault.conflict("审批已到期或已使用");
        audit.record(a, "tool.approval.bound", row.id() + "/" + run);
    }

    void consume(Actor a, UUID ticket, String agent, String name) {
        if (db.update(
                        """
insert into cw_invocation_use(id,tool)
select t.id,? from cw_invocation t join cw_invocation_policy p using(project,agent_key,revision)
where t.project=? and t.id=? and t.deployment_version=? and t.expires_at>clock_timestamp() and t.state='USED'
on conflict do nothing
""",
                        name,
                        a.project(),
                        ticket, deployment(a.project(), agent))
                != 1) throw Fault.conflict("本工具的单次批准已失效或已用完");
        audit.record(a, "tool.approval.consumed", ticket + "/" + name);
    }

    /** Roll back only an unconsumed binding owned by this exact failed admission. */
    void rollback(String project, String client, String user, UUID run) {
        db.update("""
                update cw_invocation t set state='APPROVED',version=version+1,run_id=null
                where project=? and client=? and requester=? and run_id=? and state='USED'
                  and not exists(select 1 from cw_invocation_use u where u.id=t.id)
                """, project, client, user, run);
    }

    private record Expired(UUID id, String project, UUID run) {}

    @Scheduled(fixedDelay = 60000)
    public void purge() {
        var candidates = db.query("""
                select id,project,run_id from cw_invocation
                where purge_at<=clock_timestamp() order by purge_at,id limit 256
                """, (rs, n) -> new Expired(rs.getObject(1, UUID.class), rs.getString(2),
                rs.getObject(3, UUID.class)));
        var grouped = candidates.stream().collect(java.util.stream.Collectors.groupingBy(Expired::project));
        grouped.forEach((project, rows) -> {
            var ids = new HashSet<UUID>();
            for (var row : rows) if (row.run() != null) ids.add(row.run());
            var live = ids.isEmpty() ? Set.<UUID>of() : runs.active(project, ids);
            for (var row : rows) {
                if (row.run() != null && live.contains(row.run())) continue;
                db.update("""
                        delete from cw_invocation where project=? and id=?
                         and run_id is not distinct from ? and purge_at<=clock_timestamp()
                        """, project, row.id(), row.run());
            }
        });
    }
}
