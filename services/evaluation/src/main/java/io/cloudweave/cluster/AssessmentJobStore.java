package io.cloudweave.cluster;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

@Component
final class AssessmentJobStore extends JobOutbox {
    private final JdbcTemplate db;
    private final RocketSettings settings;

    AssessmentJobStore(JdbcTemplate db, RocketSettings settings) {
        super(settings, JobSignal.Kind.EVAL);
        this.db = db;
        this.settings = settings;
    }

    @Override
    void insert(UUID job, JobSignal.Kind kind) {
        db.update("insert into cw_assessment_delivery(id,kind) values(?,?)", job, kind.name());
    }

    // One short autocommit statement. Do not hold a database lock while waiting for a broker.
    @Override
    Optional<Delivery> claim() {
        UUID lease = UUID.randomUUID();
        return db.query("""
                update cw_assessment_delivery set attempts=attempts+1, lease=?, next_at=now()+interval '30 seconds'
                where id=(select id from cw_assessment_delivery
                  where received_at is null and dead_at is null and attempts<? and next_at<=statement_timestamp()
                  order by next_at,id limit 1 for update skip locked)
                returning id,kind
                """, (r, i) -> new Delivery(new JobSignal(r.getObject(1, UUID.class),
                        JobSignal.Kind.valueOf(r.getString(2))), lease), lease, settings.attempts()).stream().findFirst();
    }

    @Override
    void sent(Delivery delivery) {
        db.update("""
                update cw_assessment_delivery set sent_at=now(),lease=null,last_error=null,
                  next_at=now()+interval '2 minutes'
                where id=? and lease=?
                """, delivery.signal().id(), delivery.lease());
    }

    @Override
    void failed(Delivery delivery, String reason) {
        db.update("""
                update cw_assessment_delivery set lease=null,last_error=?,
                  next_at=now()+least(300, power(2,attempts))*interval '1 second',
                  dead_at=case when attempts>=? then now() end
                where id=? and lease=? and received_at is null
                """, reason, settings.attempts(), delivery.signal().id(), delivery.lease());
    }

    @Override
    boolean receive(JobSignal signal) {
        // Delivery can beat the producer's ACK or arrive after an ambiguous timeout.
        return db.update("""
                update cw_assessment_delivery set received_at=now(),dead_at=null,last_error=null
                where id=? and kind=? and received_at is null and attempts>0
                """, signal.id(), signal.kind().name()) == 1;
    }

    @Override
    void release(JobSignal signal) {
        db.update("update cw_assessment_delivery set received_at=null where id=? and kind=?",
                signal.id(), signal.kind().name());
    }

    @Override
    void purge() {
        db.update("""
                update cw_assessment_delivery set dead_at=now(),lease=null,last_error='RECEIPT_TIMEOUT'
                where received_at is null and dead_at is null and attempts>=? and next_at<=now()
                """, settings.attempts());
        db.update("""
                delete from cw_assessment_delivery where id in (select id from cw_assessment_delivery
                  where received_at is not null and created_at<now()-interval '7 days'
                  order by created_at limit 500 for update skip locked)
                """);
    }
}
