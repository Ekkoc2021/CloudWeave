package io.cloudweave.resilience;

import io.cloudweave.cluster.OnlineStore;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;

/**
 * Admission is a short transaction. A single half-open probe owns the next generation. Late
 * completions from older generations cannot close a newer circuit.
 */
@Service
public class CircuitBreaker {
    public record Key(String project, String policy, String provider, String model) {}

    public record Permit(Key key, long generation, boolean probe) {}

    public record State(
            String policy,
            String provider,
            String model,
            int failures,
            Instant openUntil,
            boolean probing) {}

    private record Row(long generation, boolean closed, boolean due) {}

    private final JdbcTemplate db;
    private final Optional<OnlineStore> online;
    private final TransactionTemplate legacy;

    CircuitBreaker(
            JdbcTemplate db,
            PlatformTransactionManager transactions,
            Optional<OnlineStore> online) {
        this.online = online;
        this.legacy = new TransactionTemplate(transactions);
        this.db = online.map(OnlineStore::jdbc).orElse(db);
    }

    private static final String SCOPE =
            " where project=? and policy_ref=? and provider=? and model=?";

    public Optional<Permit> acquire(Key k) {
        if (online.isPresent()) return online.get().transaction(() -> acquireLocked(k));
        return legacy.execute(ignored -> acquireLocked(k));
    }

    private Optional<Permit> acquireLocked(Key k) {
        db.update(
                """
                insert into cw_breaker(project,policy_ref,provider,model)
                values(?,?,?,?) on conflict do nothing
                """,
                k.project,
                k.policy,
                k.provider,
                k.model);
        var row =
                db.queryForObject(
                        """
                        select generation, open_until is null, open_until<=clock_timestamp()
                        from cw_breaker
                        """
                                + SCOPE
                                + " for update",
                        (r, i) -> new Row(r.getLong(1), r.getBoolean(2), r.getBoolean(3)),
                        k.project,
                        k.policy,
                        k.provider,
                        k.model);
        if (row.closed) return Optional.of(new Permit(k, row.generation, false));
        if (!row.due) return Optional.empty();
        // The probe lease outlives the maximum run budget. A crashed worker cannot hold it forever.
        db.update(
                """
                update cw_breaker set generation=generation+1,probing=true,
                    open_until=clock_timestamp()+interval '110 seconds'
                """
                        + SCOPE,
                k.project,
                k.policy,
                k.provider,
                k.model);
        return Optional.of(new Permit(k, row.generation + 1, true));
    }

    /** An aborted subscriber is not evidence of provider failure or recovery. */
    public void abandon(Permit permit) {
        if (!permit.probe()) return;
        var k = permit.key();
        db.update(
                "update cw_breaker set probing=false,open_until=clock_timestamp()"
                        + SCOPE
                        + " and generation=? and probing",
                k.project,
                k.policy,
                k.provider,
                k.model,
                permit.generation);
    }

    public void finish(Permit permit, boolean failed, ResiliencePolicy policy) {
        finish(permit, failed, policy.threshold(), policy.cooldownSeconds());
    }

    public void finish(Permit permit, boolean failed, int threshold, int cooldownSeconds) {
        var k = permit.key();
        if (!failed) {
            db.update(
                    """
                    update cw_breaker set failures=0,open_until=null,probing=false
                    """
                            + SCOPE
                            + " and generation=?",
                    k.project,
                    k.policy,
                    k.provider,
                    k.model,
                    permit.generation);
            return;
        }
        db.update(
                """
                update cw_breaker set failures=failures+1,probing=false,
                    generation=generation+case when probing or failures+1>=? then 1 else 0 end,
                    open_until=case when probing or failures+1>=?
                      then clock_timestamp()+?*interval '1 second' else null end
                """
                        + SCOPE
                        + " and generation=?",
                threshold,
                threshold,
                cooldownSeconds,
                k.project,
                k.policy,
                k.provider,
                k.model,
                permit.generation);
    }

    public List<State> list(String project) {
        return db.query(
                """
                select policy_ref,provider,model,failures,open_until,probing from cw_breaker
                 where project=? and (failures>0 or probing) order by policy_ref,provider,model
                """,
                (r, i) ->
                        new State(
                                r.getString(1),
                                r.getString(2),
                                r.getString(3),
                                r.getInt(4),
                                r.getTimestamp(5) == null ? null : r.getTimestamp(5).toInstant(),
                                r.getBoolean(6)),
                project);
    }
}
