package io.cloudweave.cluster;

import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.Optional;
import java.util.UUID;

/** Delivery contract. Only a job producer assembles a local store. No broker call is part of a DB transaction. */
public abstract class JobOutbox {
    record Delivery(JobSignal signal, UUID lease) {}

    private final RocketSettings settings;
    private final JobSignal.Kind owner;

    JobOutbox(RocketSettings settings, JobSignal.Kind owner) {
        this.settings = settings;
        this.owner = owner;
    }

    public final void append(UUID job, JobSignal.Kind kind) {
        if (owner != null && owner != kind) throw new IllegalArgumentException("Job belongs to another domain");
        if (!settings.enabled()) return;
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Job and outbox must commit together");
        insert(job, kind);
    }

    abstract void insert(UUID job, JobSignal.Kind kind);
    abstract Optional<Delivery> claim();
    abstract void sent(Delivery delivery);
    abstract void failed(Delivery delivery, String reason);
    abstract boolean receive(JobSignal signal);
    abstract void release(JobSignal signal);
    abstract void purge();
}
