package io.cloudweave.reservation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;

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
        for (var entry : store.recoveryBatch()) {
            var key = entry.key();
            try {
                if (entry.releasing() || terminal(key)) admission.release(key);
            } catch (RuntimeException failure) {
                log.warn("Reservation recovery will retry, run={}", key.run(), failure);
            }
        }
    }

    private boolean terminal(ReservationStore.Key key) {
        return Boolean.TRUE.equals(primary.queryForObject("""
                select exists(select from cw_run where id=? and project=?
                   and status in ('completed','failed','cancelled'))
                """, Boolean.class, key.run(), key.project()));
    }
}
