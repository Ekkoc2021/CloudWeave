package io.cloudweave.reservation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.List;

/** A worker crash can occur before release() or between the two releases. Recover both windows. */
final class ReservationRecovery {
    private static final Logger log = LoggerFactory.getLogger(ReservationRecovery.class);
    private final Admission admission;
    private final ReservationStore store;
    private final JdbcTemplate primary;

    ReservationRecovery(Admission admission, ReservationStore store, JdbcTemplate primary) {
        this.admission = admission;
        this.store = store;
        this.primary = primary;
    }

    @Scheduled(fixedDelayString = "${cw.reservation.recovery-ms:15000}",
            initialDelayString = "${cw.reservation.recovery-ms:15000}")
    void recover() {
        for (var entry : recoveryBatch()) {
            var key = entry.key();
            try {
                if (entry.releasing() || terminal(key)) admission.release(key);
            } catch (RuntimeException failure) {
                log.warn("Reservation recovery will retry, run={}", key.run(), failure);
            }
        }
    }

    private List<ReservationStore.Entry> recoveryBatch() {
        // Rotate active runs even when the oldest ones are still healthy. A crash never loses a record.
        return store.ledger().query("""
                with batch as (
                  select project,run_id,xid from cw_reservation
                  where state in ('CONFIRMED','READY')
                  order by checked_at limit 32 for update skip locked
                )
                update cw_reservation r set checked_at=clock_timestamp()
                from batch where r.project=batch.project and r.run_id=batch.run_id and r.xid=batch.xid
                returning r.*
                """, ReservationStore.ENTRY);
    }

    private boolean terminal(ReservationStore.Key key) {
        return Boolean.TRUE.equals(primary.queryForObject("""
                select exists(select from cw_run where id=? and project=?
                   and status in ('completed','failed','cancelled'))
                """, Boolean.class, key.run(), key.project()));
    }
}
