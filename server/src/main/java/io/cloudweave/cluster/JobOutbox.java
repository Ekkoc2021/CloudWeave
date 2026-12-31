package io.cloudweave.cluster;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Optional;
import java.util.UUID;

@Component
public class JobOutbox {
    record Delivery(JobSignal signal, UUID lease) {}
    private final JdbcTemplate db;
    private final RocketSettings settings;

    JobOutbox(JdbcTemplate db, RocketSettings settings) {
        this.db = db;
        this.settings = settings;
    }

    public void append(UUID job, JobSignal.Kind kind) {
        if (!settings.enabled()) return;
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Job and outbox must commit together");
        db.update("insert into cw_job_outbox(id,kind) values(?,?)", job, kind.name());
    }

    // One short autocommit statement. Do not hold a database lock while waiting for a broker.
    Optional<Delivery> claim() {
        UUID lease = UUID.randomUUID();
        return db.query("""
                update cw_job_outbox set attempts=attempts+1, lease=?, next_at=now()+interval '30 seconds'
                where id=(select id from cw_job_outbox
                  where received_at is null and dead_at is null and attempts<? and next_at<=statement_timestamp()
                  order by next_at,id limit 1 for update skip locked)
                returning id,kind
                """, (r, i) -> new Delivery(new JobSignal(r.getObject(1, UUID.class),
                        JobSignal.Kind.valueOf(r.getString(2))), lease), lease, settings.attempts()).stream().findFirst();
    }

    void sent(Delivery delivery) {
        db.update("""
                update cw_job_outbox set sent_at=now(),lease=null,last_error=null,
                  next_at=now()+interval '2 minutes'
                where id=? and lease=?
                """, delivery.signal.id(), delivery.lease);
    }

    void failed(Delivery delivery, String reason) {
        db.update("""
                update cw_job_outbox set lease=null,last_error=?,
                  next_at=now()+least(300, power(2,attempts))*interval '1 second',
                  dead_at=case when attempts>=? then now() end
                where id=? and lease=? and received_at is null
                """, reason, settings.attempts(), delivery.signal.id(), delivery.lease);
    }

    boolean receive(JobSignal signal) {
        // Delivery can beat the producer's ACK or arrive after an ambiguous timeout.
        return db.update("""
                update cw_job_outbox set received_at=now(),dead_at=null,last_error=null
                where id=? and kind=? and received_at is null and attempts>0
                """, signal.id(), signal.kind().name()) == 1;
    }

    void release(JobSignal signal) {
        db.update("update cw_job_outbox set received_at=null where id=? and kind=?",
                signal.id(), signal.kind().name());
    }

    void purge() {
        db.update("""
                update cw_job_outbox set dead_at=now(),lease=null,last_error='RECEIPT_TIMEOUT'
                where received_at is null and dead_at is null and attempts>=? and next_at<=now()
                """, settings.attempts());
        db.update("""
                delete from cw_job_outbox where id in (select id from cw_job_outbox
                  where received_at is not null and created_at<now()-interval '7 days'
                  order by created_at limit 500 for update skip locked)
                """);
    }
}
