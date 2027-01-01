package io.cloudweave.reservation;

import org.apache.seata.core.context.RootContext;
import org.apache.seata.core.model.GlobalStatus;
import org.apache.seata.tm.api.GlobalTransactionContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.cloudweave.reservation.ReservationStore.*;

/** The worker owns the run claim. This gate reserves resources, never performs an external side effect. */
public final class Admission {
    private static final Logger log = LoggerFactory.getLogger(Admission.class);
    private final RuntimeSlot slots;
    private final ModelReservations remote;
    private final ReservationStore store;
    private final int readyTimeoutMs;

    Admission(RuntimeSlot slots, ModelReservations remote, ReservationStore store, int readyTimeoutMs) {
        if (readyTimeoutMs < 1 || readyTimeoutMs > 15000) {
            throw new IllegalArgumentException("Expected ready timeout in [1,15000] ms");
        }
        this.slots = slots;
        this.remote = remote;
        this.store = store;
        this.readyTimeoutMs = readyTimeoutMs;
    }

    /** False signals a capacity conflict or a stale claim. Infrastructure failures are never fail-open. */
    public boolean acquire(String project, UUID run, long tokens) {
        ReservationStore.validate(project, run);
        if (tokens < 1) throw new IllegalArgumentException("Expected positive token reservation");
        if (RootContext.inGlobalTransaction()) {
            throw new IllegalStateException("Admission must own its Seata transaction");
        }
        Entry previous = store.winner(project, run).orElse(null);
        if (previous != null) {
            if (previous.tokens() != tokens || previous.releasing() || previous.state() == State.RELEASED) return false;
            return awaitReady(previous.key());
        }
        Key key = reserve(project, run, tokens);
        return key != null && awaitReady(key);
    }

    private Key reserve(String project, UUID run, long tokens) {
        var tx = GlobalTransactionContext.createNew();
        try {
            tx.begin(15000, "cw-runtime-admission");
            Key key = new Key(project, run, tx.getXid());
            boolean accepted;
            try {
                accepted = slots.hold(null, project, run.toString(), tokens) && remote.prepare(project, run, tokens);
            } catch (RuntimeException | Error rejected) {
                try {
                    tx.rollback();
                } catch (Exception uncertain) {
                    rejected.addSuppressed(uncertain);
                }
                throw rejected;
            }
            if (!accepted) {
                tx.rollback();
                return null;
            }
            // After asking for commit, only the TC can retry the decision. Never guess and send a rollback.
            tx.commit();
            if (tx.getLocalStatus() != GlobalStatus.Committed) {
                throw new IllegalStateException("Reservation transaction pending, run=" + run);
            }
            return key;
        } catch (Exception failure) {
            throw new IllegalStateException("Reservation admission unavailable, run=" + run, failure);
        } finally {
            if (tx.getXid() != null && tx.getXid().equals(RootContext.getXID())) RootContext.unbind();
        }
    }

    private boolean awaitReady(Key key) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(readyTimeoutMs);
        do {
            Entry current = store.lookup(key).orElseThrow();
            if (current.releasing() || current.state() == State.CANCELLED || current.state() == State.RELEASED) {
                return false;
            }
            if (current.state() == State.READY) return true;
            if (current.state() == State.CONFIRMED && remote.ready(key.project(), key.run(), key.xid())) {
                return markReady(key);
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting for confirmation", interrupted);
            }
        } while (System.nanoTime() < deadline);
        throw new IllegalStateException("Reservation confirmations pending, run=" + key.run());
    }

    private boolean markReady(Key key) {
        store.ledger().update("""
                update cw_reservation set state='READY',changed_at=clock_timestamp()
                where project=? and run_id=? and xid=? and state='CONFIRMED' and not release_requested
                """, key.project(), key.run(), key.xid());
        return store.lookup(key).map(e -> e.state() == State.READY && !e.releasing()).orElse(false);
    }

    /** Idempotent. A failed remote reply is retried from the durable intent and the worker's terminal status. */
    public void release(String project, UUID run) {
        try {
            store.winner(project, run).ifPresent(entry -> release(entry.key()));
        } catch (RuntimeException failure) {
            log.warn("Reservation release deferred, run={}", run, failure);
        }
    }

    void release(Key key) {
        if (store.ledger().update("""
                update cw_reservation set release_requested=true,changed_at=clock_timestamp()
                where project=? and run_id=? and xid=? and state in ('CONFIRMED','READY')
                """, key.project(), key.run(), key.xid()) != 1) return;
        if (remote.release(key.project(), key.run(), key.xid())) {
            store.release(key);
        } else {
            log.warn("Model release not yet confirmed, run={}", key.run());
        }
    }
}
