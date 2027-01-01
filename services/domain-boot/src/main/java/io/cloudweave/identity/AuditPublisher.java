package io.cloudweave.identity;

import io.cloudweave.common.Audit;
import io.cloudweave.identity.IdentityMessages.Entry;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Each domain commits audit intent with its business change. IAM deduplicates by event ID. */
@Component
@ConditionalOnExpression("'${cw.domain}' != 'iam'")
final class AuditPublisher implements Audit, SmartLifecycle {
    private final JdbcTemplate db;
    private final IdentityClient client;
    private final boolean isolated;
    private final AtomicBoolean pending = new AtomicBoolean();
    private volatile ScheduledExecutorService pump;

    AuditPublisher(JdbcTemplate db, IdentityClient client, @Value("${cw.isolated.enabled:false}") boolean isolated) {
        this.db = db;
        this.client = client;
        this.isolated = isolated;
    }

    @Override
    public void record(Actor actor, String action, String target) {
        var event = new Entry(UUID.randomUUID(), actor.project(), actor.client(), actor.user(), action, target);
        if (isolated) db.update("""
                insert into cw_audit_outbox(id,project,client,actor,action,target) values(?,?,?,?,?,?)
                """, event.id(), event.project(), event.client(), event.actor(), event.action(), event.target());
        // Pre-isolation compatibility deployments have no outbox. They still use the IAM API.
        Runnable publish = isolated ? this::wake : () -> client.append(event);
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() {
                    publish.run();
                }
            });
        } else publish.run();
    }

    // A single bounded wake-up avoids holding a business connection while waiting for IAM.
    private void wake() {
        var active = pump;
        if (active == null || !pending.compareAndSet(false, true)) return;
        try {
            active.execute(() -> {
                pending.set(false);
                flush();
            });
        } catch (RejectedExecutionException stopped) {
            pending.set(false);
        }
    }

    void flush() {
        try {
            var batch = db.query("""
                    select id,project,client,actor,action,target from cw_audit_outbox
                    order by created_at,id limit 64
                    """, (rs, n) -> new Entry(rs.getObject(1, UUID.class), rs.getString(2),
                            rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6)));
            for (var event : batch) {
                if (Thread.currentThread().isInterrupted()) return;
                client.append(event);
                db.update("delete from cw_audit_outbox where id=?", event.id());
            }
            if (batch.size() == 64) wake();
        } catch (RuntimeException failure) {
            LoggerFactory.getLogger(AuditPublisher.class)
                    .warn("Audit retry deferred, cause={}", failure.getClass().getSimpleName());
        }
    }

    @Override public synchronized void start() {
        if (!isolated || pump != null) return;
        pump = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon(true).name("cw-audit-publisher").factory());
        pump.scheduleWithFixedDelay(this::flush, 2, 2, TimeUnit.SECONDS);
    }

    @Override public synchronized void stop() {
        var active = pump;
        pump = null;
        pending.set(false);
        if (active != null) active.shutdownNow();
    }

    @Override public boolean isRunning() {
        return pump != null;
    }
}
