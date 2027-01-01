package io.cloudweave.governance;

import io.cloudweave.common.Fault;
import io.cloudweave.governance.BillingPort.Request;
import io.cloudweave.governance.BillingPort.Reservation;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Each atomic operation is one server statement. No client callback while the billing lock is held.
 */
@Component
final class AtomicBilling {
    enum Mode {
        COMPAT,
        EXPLICIT,
        ATOMIC
    }

    private final Mode mode;
    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final TokenWindows windows;
    private final boolean capture;
    private static final int DEFAULT_TPM = Quota.defaults().tpm();

    AtomicBilling(
            JdbcTemplate db,
            TransactionTemplate transactions,
            TokenWindows windows,
            @Value("${cw.billing.mode:ATOMIC}") Mode mode,
            @Value("${cw.billing.capture:false}") boolean capture,
            @Value("${cw.billing.fused:true}") boolean fused) {
        this.db = db;
        this.transactions = transactions;
        this.windows = windows;
        boolean implicit =
                db.getDataSource() instanceof com.zaxxer.hikari.HikariDataSource pool
                        && pool.isAutoCommit();
        this.mode = !fused ? Mode.COMPAT : mode == Mode.ATOMIC && !implicit ? Mode.EXPLICIT : mode;
        this.capture = capture;
    }

    boolean compatible() {
        return mode == Mode.COMPAT;
    }

    <T> T transactional(Supplier<T> operation) {
        return transactions.execute(status -> operation.get());
    }

    private record Timed<T>(T result, long lockUs, long serverUs) {}

    private static <T> Timed<T> timed(ResultSet row, T result) throws SQLException {
        return new Timed<>(result, row.getLong("wait_us"), row.getLong("server_us"));
    }

    private <T> T execute(boolean reserve, Supplier<Timed<T>> statement) {
        boolean joined = TransactionSynchronizationManager.isActualTransactionActive();
        boolean explicit = mode == Mode.EXPLICIT && !joined;
        long start = System.nanoTime();
        long[] completed = {0};
        Timed<T> value;
        if (explicit) {
            value =
                    transactional(
                            () -> {
                                var output = statement.get();
                                completed[0] = System.nanoTime();
                                return output;
                            });
        } else value = statement.get();
        long end = System.nanoTime();
        RunProbe.measure(
                reserve,
                end - start,
                value.lockUs,
                value.serverUs,
                explicit ? end - completed[0] : -1);
        return value.result();
    }

    Reservation reserve(Request r) {
        UUID id = UUID.randomUUID();
        return execute(
                true,
                () ->
                        db.queryForObject(
                                "select * from cw_reserve_once(?,?,?,?,?,?,?,?,?,?)",
                                (row, n) -> {
                                    String denial = row.getString("denial");
                                    if ("WINDOW_MISMATCH".equals(denial))
                                        throw new Fault(503, "WINDOW_MISMATCH", "资源统计不一致，已暂停本次准入");
                                    return timed(
                                            row,
                                            new Reservation(
                                                    id,
                                                    r,
                                                    new Quota.Rate(
                                                            row.getLong("in_rate"),
                                                            row.getLong("out_rate")),
                                                    row.getObject("utc_day", LocalDate.class),
                                                    row.getLong("amount"),
                                                    denial,
                                                    row.getBoolean("downgrade")));
                                },
                                r.project(),
                                id,
                                r.runId(),
                                r.origin(),
                                r.model(),
                                r.input(),
                                r.output(),
                                windows.deployment().name(),
                                DEFAULT_TPM,
                                capture));
    }

    void settle(Reservation r, int input, int output, boolean reported, boolean ok, long ms) {
        long cost = r.rate().cost(input, output);
        execute(
                false,
                () ->
                        db.queryForObject(
                                "select * from cw_settle_once(?,?,?,?,?,?,?,?,?,?,?)",
                                (row, n) -> timed(row, true),
                                r.request().project(),
                                r.id(),
                                input,
                                output,
                                cost,
                                reported ? "REPORTED" : "ESTIMATED",
                                ok ? "OK" : "ERROR",
                                ms,
                                r.day(),
                                r.reserved(),
                                capture));
    }
}
