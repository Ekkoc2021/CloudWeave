package io.cloudweave.context;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.runtime.Execution;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
class SessionMemory {
    private final JdbcTemplate db;
    private final Json json;
    private final Audit audit;
    private final Identities identities;

    SessionMemory(JdbcTemplate db, Json json, Audit audit, Identities identities) {
        this.db = db;
        this.json = json;
        this.audit = audit;
        this.identities = identities;
    }

    int ordinal(Execution e) {
        var run = e.task.run();
        return db.queryForObject(
                """
select count(*)+1 from cw_run where project=? and client=? and actor=? and agent_key=? and conversation_id=?
and release_id=? and status='completed' and forgotten_at is null
""",
                Integer.class,
                e.actor.project(),
                e.actor.client(),
                e.actor.user(),
                run.agentKey(),
                run.conversationId(),
                run.releaseId());
    }

    // Propagate only citation IDs, not text. Future reads recheck even indirect dependencies.
    void inherit(Execution e, List<SqlContext.Frame> frames) {
        if (frames.isEmpty()) return;
        var run = e.task.run();
        int rows =
                db.update(
                        """
with inherited as (
select distinct case when jsonb_exists(c,'memoryId') then c else jsonb_build_object('sourceId',c->>'sourceId') end as link from cw_run h,
lateral jsonb_array_elements(h.citations||h.context_sources) c
where h.project=? and h.client=? and h.actor=? and h.agent_key=? and h.conversation_id=? and h.release_id=?
and jsonb_exists(?::jsonb,h.id::text) and h.forgotten_at is null limit 257
), links as (select coalesce(jsonb_agg(link),'[]'::jsonb) refs from inherited)
update cw_run r set context_sources=links.refs from links where r.id=? and r.status='running'
and jsonb_array_length(links.refs)<=256 and cw_live_sources(r.project,links.refs)
""",
                        e.actor.project(),
                        e.actor.client(),
                        e.actor.user(),
                        run.agentKey(),
                        run.conversationId(),
                        run.releaseId(),
                        json.write(frames.stream().map(SqlContext.Frame::id).toList()),
                        run.runId());
        if (rows != 1) throw Fault.conflict("记忆来源已变更或依赖过多，请开始新会话");
    }

    void record(UUID id, ContextAssembly.Trace trace) {
        db.update(
                "update cw_run set context_trace=?::jsonb where id=? and status='running'",
                json.write(trace),
                id);
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> trace(Actor a, UUID id) {
        return db
                .query(
                        """
                        select coalesce(context_trace,'{"mode":"OFF"}'::jsonb) from cw_run
                        where id=? and project=? and client=? and actor=? and forgotten_at is null
                        """,
                        (rs, n) -> (Map<String, Object>) json.read(rs.getString(1), Map.class),
                        id,
                        a.project(),
                        a.client(),
                        a.user())
                .stream()
                .findFirst()
                .orElseThrow(Fault::missing);
    }

    record Erasure(int erased, int pendingCleanup) {}

    @Transactional
    public Erasure erase(Actor a, UUID id, UUID release) {
        identities.fresh(a);
        // Same admission lock as RunStore.create. A forgotten idempotency key must never replay a
        // tool.
        db.query(
                "select pg_advisory_xact_lock(hashtextextended(?,0))",
                rs -> {},
                "cw.project." + a.project());
        var keys =
                db.queryForList(
                        """
select distinct agent_key from cw_run where flow_id is null and conversation_id=? and release_id=? and project=? and client=? and actor=?
""",
                        String.class,
                        id,
                        release,
                        a.project(),
                        a.client(),
                        a.user());
        if (keys.size() != 1 || !a.canUse(keys.getFirst())) throw Fault.missing();
        if (Boolean.TRUE.equals(
                db.queryForObject(
                        "select exists(select 1 from cw_run where conversation_id=? and status in"
                                + " ('queued','running'))",
                        Boolean.class,
                        id))) throw Fault.conflict("请先结束正在运行的任务");
        identities.fresh(a);
        int erased =
                db.update(
                        """
update cw_run set forgotten_at=clock_timestamp(),request='{}',answer=null,citations='[]',context_sources='[]',
error=null,context_trace=null,memory_eligible=false where conversation_id=? and release_id=? and project=? and client=? and actor=? and agent_key=? and forgotten_at is null
""",
                        id,
                        release,
                        a.project(),
                        a.client(),
                        a.user(),
                        keys.getFirst());
        db.update(
                "delete from cw_event where run_id in (select id from cw_run where"
                        + " conversation_id=? and release_id=? and forgotten_at is not null)",
                id,
                release);
        int pending =
                db.queryForObject(
                        "select count(*) from cw_viking_cleanup c join cw_run r on r.id=c.run_id"
                                + " where r.conversation_id=? and r.release_id=?",
                        Integer.class,
                        id,
                        release);
        if (erased > 0) audit.record(a, "memory.erased", id + "/" + release);
        return new Erasure(erased, pending);
    }
}
