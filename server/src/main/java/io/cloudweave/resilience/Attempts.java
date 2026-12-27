package io.cloudweave.resilience;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import io.cloudweave.runtime.Execution;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;

@Service
public class Attempts {
    public record Entry(
            UUID runId,
            String agent,
            String policy,
            String model,
            int attempt,
            String outcome,
            long durationMs,
            Instant at) {}

    private final JdbcTemplate db;

    Attempts(JdbcTemplate db) {
        this.db = db;
    }

    public void checkActive(Execution e) {
        if (Thread.currentThread().isInterrupted() || !Instant.now().isBefore(e.task.due()))
            throw new Fault(504, "TIMEOUT", "运行已到达截止时间");
        if (!Boolean.TRUE.equals(
                db.queryForObject(
                        """
select exists(select 1 from cw_run where id=? and status='running' and due_at>clock_timestamp() and (idle_seconds=0 or progress_at+idle_seconds*interval '1 second'>clock_timestamp()) and (context_sources='[]'::jsonb or cw_live_sources(project,context_sources)) and (flow_id is null or cw_flow_active(flow_id)))
""",
                        Boolean.class,
                        e.task.run().runId()))) throw new Fault(409, "RUN_STOPPED", "运行已停止");
    }

    public void record(Execution e, String ref, int attempt, String outcome, long start) {
        long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        db.update(
                """
                insert into cw_attempt(run_id,policy_ref,model_ref,attempt,outcome,duration_ms)
                values(?,?,?,?,?,?)
                """,
                e.task.run().runId(),
                e.spec.policyRef() == null ? "default" : e.spec.policyRef(),
                ref == null ? "default" : ref,
                attempt,
                outcome,
                duration);
    }

    public List<Entry> recent(Actor actor, UUID runId) {
        actor.manage();
        return db.query(
                """
select a.run_id,r.agent_key,a.policy_ref,a.model_ref,a.attempt,a.outcome,a.duration_ms,a.created_at
  from cw_attempt a join cw_run r on a.run_id=r.id
 where r.project=? and a.run_id=coalesce(?,a.run_id) order by a.id desc limit 100
""",
                (r, i) ->
                        new Entry(
                                r.getObject(1, UUID.class),
                                r.getString(2),
                                r.getString(3),
                                r.getString(4),
                                r.getInt(5),
                                r.getString(6),
                                r.getLong(7),
                                r.getTimestamp(8).toInstant()),
                actor.project(),
                runId);
    }
}
