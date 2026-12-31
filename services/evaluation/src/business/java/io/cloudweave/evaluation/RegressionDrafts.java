package io.cloudweave.evaluation;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.Identities;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** A scanner tick builds at most one regression suite, never runs a model or approves its own result. */
@Component
class RegressionDrafts {
    private final List<QualityLoop.Guard> guards;
    private final AtomicInteger cursor = new AtomicInteger();
    private final JdbcTemplate db;
    private final Identities identities;
    private final AlertCases cases;
    private final AlertMonitoring monitor;

    RegressionDrafts(
            QualityLoop config, JdbcTemplate db, Identities identities, AlertCases cases,
            AlertMonitoring monitor) {
        this.guards = config.drafts();
        this.db = db;
        this.identities = identities;
        this.cases = cases;
        this.monitor = monitor;
    }

    record Candidate(UUID id, int version, ContinuousEvaluation.Grant owner) {}

    boolean enabled() {
        return !guards.isEmpty();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void advance() {
        if (!enabled()) return;
        var guard = guards.get(Math.floorMod(cursor.getAndIncrement(), guards.size()));
        var rows = db.query(
                """
                select c.id,c.version,r.project,r.client,r.actor,r.auth_until
                from cw_eval_alert c join cw_eval_alert_rule r on r.id=c.rule_id
                where r.project=? and r.id=? and r.state='ACTIVE' and c.state='OPEN'
                  and (r.auth_until is null or r.auth_until>clock_timestamp())
                order by c.created_at,c.id limit 1 for update of r,c skip locked
                """,
                (r, n) -> {
                    var until = r.getTimestamp("auth_until");
                    var owner = new ContinuousEvaluation.Grant(
                            r.getString("project"), r.getString("client"), r.getString("actor"),
                            until == null ? null : until.toInstant());
                    return new Candidate(r.getObject("id", UUID.class), r.getInt("version"), owner);
                },
                guard.project(), guard.rule());
        if (rows.isEmpty()) return;
        var candidate = rows.getFirst();
        var actor = candidate.owner().resolve(identities);
        if (!candidate.owner().owns(actor) || !actor.project().equals(guard.project()))
            throw Fault.forbidden();
        cases.regression(actor, candidate.id(), new AlertCases.Version(candidate.version()));
        monitor.log(actor, candidate.id(), "AUTO_DRAFT", null);
    }
}
