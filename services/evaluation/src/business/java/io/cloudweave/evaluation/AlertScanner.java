package io.cloudweave.evaluation;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.Identities;
import io.cloudweave.production.Drain;

import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.atomic.AtomicReference;

@Component
@ConditionalOnProperty(name = "cw.evaluation.alerts-enabled", matchIfMissing = true)
@io.cloudweave.cluster.RunsOn(io.cloudweave.cluster.NodeRoles.Role.EVAL)
class AlertScanner {
    private final AlertMonitoring monitor;
    private final Identities identities;
    private final Drain drain;
    private final TransactionTemplate tx;
    private final RegressionDrafts drafts;

    AlertScanner(
            AlertMonitoring monitor,
            Identities identities,
            Drain drain,
            RegressionDrafts drafts,
            PlatformTransactionManager manager) {
        this.drafts = drafts;
        this.monitor = monitor;
        this.identities = identities;
        this.drain = drain;
        tx = new TransactionTemplate(manager);
        tx.setTimeout(15);
    }

    // Each due rule processes at most one batch per tick with no external model or HTTP call.
    @Scheduled(fixedDelayString = "${cw.evaluation.alerts-tick-ms:2000}")
    public void tick() {
        if (!drain.acquire()) return;
        var current = new AtomicReference<AlertMonitoring.Watch>();
        try {
            tx.executeWithoutResult(
                    status ->
                            monitor.next()
                                    .ifPresent(
                                            w -> {
                                                current.set(w);
                                                monitor.advance(w, w.owner().resolve(identities));
                                            }));
            // Draft failures must not undo detection or increment the rule's scan failure counter.
            if (drafts.enabled()) {
                try {
                    tx.executeWithoutResult(status -> drafts.advance());
                } catch (RuntimeException failure) {
                    LoggerFactory.getLogger(AlertScanner.class)
                            .warn("Regression draft deferred ({})", failure.getClass().getSimpleName());
                }
            }
        } catch (RuntimeException error) {
            var watch = current.get();
            if (watch != null)
                monitor.retry(
                        watch, error instanceof Fault f && (f.status == 403 || f.status == 401));
            LoggerFactory.getLogger(AlertScanner.class)
                    .warn("Alert scan deferred or blocked ({})", error.getClass().getSimpleName());
        } finally {
            drain.release();
        }
    }
}
