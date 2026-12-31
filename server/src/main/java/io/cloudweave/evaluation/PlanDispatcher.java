package io.cloudweave.evaluation;

import io.cloudweave.common.*;
import io.cloudweave.evaluation.ContinuousEvaluation.*;
import io.cloudweave.evaluation.EvalInputs.Launch;
import io.cloudweave.identity.*;
import io.cloudweave.production.Drain;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One slot or completion per transaction. Actual model calls stay in the existing evaluation queue.
 */
@Component
@io.cloudweave.cluster.RunsOn(io.cloudweave.cluster.NodeRoles.Role.EVAL)
class PlanDispatcher {
    private final ContinuousEvaluation plans;
    private final EvaluationService service;
    private final Identities identities;
    private final EvalStore store;
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final Drain drain;
    private final Audit audit;

    PlanDispatcher(
            ContinuousEvaluation plans,
            EvaluationService service,
            Identities identities,
            EvalStore store,
            JdbcTemplate db,
            PlatformTransactionManager manager,
            Drain drain,
            Audit audit) {
        this.plans = plans;
        this.service = service;
        this.identities = identities;
        this.store = store;
        this.db = db;
        this.transaction = new TransactionTemplate(manager);
        transaction.setTimeout(15);
        this.drain = drain;
        this.audit = audit;
    }

    @Scheduled(fixedDelayString = "${cw.evaluation.plans-tick-ms:10000}")
    public void tick() {
        if (!plans.enabled() || !drain.acquire()) return;
        try {
            dispatch();
        } finally {
            drain.release();
        }
    }

    private void dispatch() {
        var locked = new AtomicReference<Row>();
        try {
            transaction.executeWithoutResult(
                    tx ->
                            plans.next()
                                    .ifPresent(
                                            row -> {
                                                locked.set(row);
                                                advance(row);
                                            }));
        } catch (RuntimeException ex) {
            var row = locked.get();
            if (row == null) throw ex;
            // A failed launch rolls back together with its audit and queue entry. Never overwrite a
            // newer decision.
            db.update(
                    """
                    update cw_eval_plan set state='ALERT',notice=?,running=false,due=null
                    where id=? and state='ACTIVE' and slot=? and due=?
                    """,
                    ex instanceof Fault f ? "BLOCKED_" + f.status : "DISPATCH_ERROR",
                    row.id(),
                    row.slot(),
                    ContinuousEvaluation.timestamp(row.due()));
            if (!(ex instanceof Fault))
                org.slf4j.LoggerFactory.getLogger(PlanDispatcher.class)
                        .warn("Plan {} stopped after {}", row.id(), ex.getClass().getSimpleName());
        }
    }

    private void advance(Row row) {
        Actor owner = row.creator().resolve(identities),
                reviewer = row.reviewer().resolve(identities);
        service.check(owner);
        service.check(reviewer);
        reviewer.own();
        if (row.running()) {
            settle(row, owner);
            return;
        }
        var s = row.spec();
        plans.validate(s);
        if (!s.selects(row.slot())) {
            finish(row, owner, row.slot() + 1, row.tokens(), null);
            return;
        }
        if (s.tokenBudget() - row.tokens() < row.reserved()) {
            finish(row, owner, row.slot(), row.tokens(), "BUDGET_RESERVE");
            return;
        }
        var base = store.job(owner, s.baseline(), false);
        var launch =
                new Launch(
                        base.suiteId(),
                        "计划巡检 " + (row.slot() + 1),
                        base.agentKey(),
                        base.judgeKey(),
                        null,
                        0);
        var job = service.start(owner, "plan-" + row.id() + "-" + row.slot(), launch);
        if (!Objects.equals(job.releaseId(), base.releaseId())
                || !Objects.equals(job.judgeReleaseId(), base.judgeReleaseId()))
            throw Fault.conflict("目标或裁判版本已变化");
        db.update(
                """
                update cw_eval_plan set last_job=?,slot=slot+1,launched=launched+1,running=true,
                due=clock_timestamp()+interval '1 second' where id=?
                """,
                job.id(),
                row.id());
        audit.record(owner, "evaluation.plan.run", row.id() + "/" + job.id());
    }

    private void settle(Row row, Actor owner) {
        var job = store.job(owner, row.lastJob(), false);
        if (Set.of("QUEUED", "RUNNING").contains(job.status())) {
            db.update(
                    "update cw_eval_plan set due=clock_timestamp()+interval '2 seconds' where id=?",
                    row.id());
            return;
        }
        if (!job.complete()) {
            finish(row, owner, row.slot(), row.tokens(), "INCOMPLETE_JOB");
            return;
        }
        var report = service.readJob(owner, job).report();
        long total = Math.addExact(row.tokens(), report.tokens());
        String alert = null;
        if (report.tokens() <= 0) alert = "MISSING_USAGE";
        else if (total > row.spec().tokenBudget()) alert = "BUDGET_EXCEEDED";
        else if (!report.passed()
                || !service.compare(owner, job.id(), row.spec().baseline()).passed())
            alert = "REGRESSION";
        finish(row, owner, row.slot(), total, alert);
    }

    private void finish(Row row, Actor a, int slot, long tokens, String alert) {
        String state = alert != null ? "ALERT" : slot >= row.spec().slots() ? "DONE" : "ACTIVE";
        db.update(
                """
                update cw_eval_plan set state=?,slot=?,tokens=?,running=false,notice=?,
                  due=case when ? then clock_timestamp()+make_interval(secs=>?) end where id=?
                """,
                state,
                slot,
                tokens,
                alert,
                "ACTIVE".equals(state),
                row.spec().intervalSeconds(),
                row.id());
        if (!"ACTIVE".equals(state)) audit.record(a, "evaluation.plan.end", row.id() + "/" + state);
    }
}
