package io.cloudweave.evaluation;

import io.cloudweave.common.*;
import io.cloudweave.evaluation.EvalModel.*;
import io.cloudweave.evaluation.EvalRecords.*;
import io.cloudweave.identity.*;
import io.cloudweave.production.Drain;
import io.cloudweave.runtime.*;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One bounded transition per transaction. External calls run on the existing Worker after commit. A
 * restart before commit rolls back both admission and cursor. A restart afterwards polls the same
 * child ID. Workers on other instances skip locked batches.
 */
@Component
@io.cloudweave.cluster.RunsOn(io.cloudweave.cluster.NodeRoles.Role.EVAL)
class EvalPump {
    private static final Logger LOG = LoggerFactory.getLogger(EvalPump.class);
    private final EvalEngine engine = new EvalEngine();
    private final EvalStore store;
    private final EvalCapture capture;
    private final RunStorePort runs;
    private final Identities identities;
    private final TransactionTemplate tx;
    private final Drain drain;
    private final Audit audit;
    private final boolean enabled;
    private final boolean live;

    EvalPump(
            EvalStore store,
            EvalCapture capture,
            RunStorePort runs,
            Identities identities,
            org.springframework.transaction.PlatformTransactionManager manager,
            Drain drain,
            Audit audit,
            @Value("${cw.evaluation.enabled:true}") boolean enabled,
            @Value("${cw.evaluation.live-enabled:true}") boolean live) {
        this.store = store;
        this.capture = capture;
        this.runs = runs;
        this.identities = identities;
        this.tx = new TransactionTemplate(manager);
        this.tx.setTimeout(15);
        this.drain = drain;
        this.audit = audit;
        this.enabled = enabled;
        this.live = live;
    }

    @org.springframework.context.event.EventListener
    public void wake(io.cloudweave.cluster.JobSignal hint) {
        if (hint.kind() == io.cloudweave.cluster.JobSignal.Kind.EVAL) tick();
    }

    @Scheduled(fixedDelayString = "${cw.evaluation.tick-ms:250}")
    public void tick() {
        if (!enabled || !drain.acquire()) return;
        try {
            for (int i = 0; i < 4 && drain.accepting(); i++) {
                if (!once()) break;
            }
        } finally {
            drain.release();
        }
    }

    private boolean once() {
        var cursor = new AtomicReference<Cursor>();
        try {
            return Boolean.TRUE.equals(
                    tx.execute(
                            status -> {
                                var work = store.claim();
                                if (work.isEmpty()) return false;
                                var w = work.get();
                                cursor.set(new Cursor(w.job().id(), w.generation()));
                                var a =
                                        identities.resolve(
                                                w.project(), w.client(), w.actor(), w.until());
                                a.manage();
                                var suite = store.suite(a, w.job().suiteId());
                                if (w.job().live()) advanceLive(w, a, suite);
                                else advanceReplay(w, a, suite);
                                return true;
                            }));
        } catch (RuntimeException ex) {
            // RunStorePort may mark the transaction rollback-only. Fail the same generation in a
            // separate transaction. Never overwrite another worker's progress or cancellation.
            var c = cursor.get();
            if (c == null) throw ex;
            String reason = ex instanceof Fault fault ? fault.code : "EVAL_ERROR";
            LOG.warn(
                    "evaluation job={} error={} type={}",
                    c.id(),
                    reason,
                    ex.getClass().getSimpleName());
            tx.executeWithoutResult(
                    status ->
                            store.unfinished(c)
                                    .ifPresent(w -> store.finish(c.id(), "FAILED", reason)));
            return false;
        }
    }

    private void advanceReplay(Work w, Actor a, Suite suite) {
        var j = w.job();
        long spent = w.spent();
        int end = Math.min(j.done() + 8, j.total());
        var rows = store.replay(j, j.done(), end);
        if (rows.size() != end - j.done()) throw Fault.conflict("缺少评测轨迹");
        var batch = new ArrayList<Sample>();
        for (var t : rows) {
            var q = suite.questions().get(j.done() + batch.size());
            batch.add(new Sample(t, engine.evaluate(q, t)));
            spent = Math.addExact(spent, t.costNano());
        }
        store.saveReplay(j, batch);
        commit(a, j, end, spent);
    }

    private void advanceLive(Work w, Actor a, Suite suite) {
        if (!live) throw new Fault(403, "LIVE_DISABLED", "在线评测已停用");
        var j = w.job();
        var q = suite.questions().get(j.done());
        long left = suite.policy().maxCostNano() - w.spent();
        if (w.target() == null) {
            if (left <= 0) throw new Fault(429, "EVAL_BUDGET", "评测预算用尽");
            var run =
                    runs.evaluate(
                            a,
                            j.agentKey(),
                            j.releaseId(),
                            j.id(),
                            j.done(),
                            new Run.Input(q.message(), null, q.inputs()),
                            false);
            store.waitFor(j.id(), run.runId(), null);
            return;
        }
        var target = runs.require(a, w.target());
        var judge = w.judge() == null ? null : runs.require(a, w.judge());
        if (!target.terminal() || judge != null && !judge.terminal()) {
            store.waitFor(j.id(), w.target(), w.judge());
            return;
        }
        boolean graded = j.judgeKey() != null && target.status().equals("completed");
        var targetEvidence = capture.summary(a, j.id(), j.done(), target, false);
        if (graded && judge == null && targetEvidence.costNano() < left) {
            var prompt = capture.prompt(q, target, suite.policy().rubric());
            var r =
                    runs.evaluate(
                            a,
                            j.judgeKey(),
                            j.judgeReleaseId(),
                            j.id(),
                            j.done(),
                            new Run.Input(prompt, null, null),
                            true);
            store.waitFor(j.id(), target.runId(), r.runId());
            return;
        }
        var judgeEvidence = judge == null ? null : capture.summary(a, j.id(), j.done(), judge, true);
        Trace trace = capture.trace(a, q, target, targetEvidence, judgeEvidence);
        var metrics = new ArrayList<>(engine.evaluate(q, trace));
        if (j.judgeKey() != null) {
            boolean split = suite.policy().rubric() != null;
            if (judge != null && judge.status().equals("completed")) {
                // Never duplicate free text from the judge in the summaries.
                for (var score : GradeMath.scores(judge.answer(), split))
                    metrics.add(
                            new Metric(score.key(), score.score(), "独立裁判评分，运行 " + judge.runId()));
            } else {
                String reason = !graded ? "目标未成功" : judge == null ? "预算用尽" : "裁判运行失败";
                metrics.add(new Metric("judge", null, reason));
                if (split)
                    for (String key : Rubric.AXES) metrics.add(new Metric(key, null, reason));
            }
        }
        store.save(w, j.done(), new Sample(EvalCapture.summary(trace), metrics));
        commit(a, j, j.done() + 1, Math.addExact(w.spent(), trace.costNano()));
    }

    private void commit(Actor a, Job j, int done, long spent) {
        store.advance(j.id(), done, spent);
        if (done == j.total()) audit.record(a, "evaluation.complete", j.id().toString());
    }
}
