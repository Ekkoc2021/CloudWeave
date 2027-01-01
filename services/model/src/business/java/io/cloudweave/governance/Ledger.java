package io.cloudweave.governance;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;

/**
 * Each transaction ends before the next network request. Price and UTC day are fixed at
 * reservation.
 */
@Service
public class Ledger implements BillingPort {
    interface PolicySync {
        void verify(String project);
        ProjectRulesPort.Version local(String project);
    }

    private PolicySync sync;

    // V42 reads the authoritative registry directly. The isolated service must validate its projection.
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void syncPolicy(PolicySync sync) { this.sync = sync; }

    private static final Quota.Rate UNKNOWN = new Quota.Rate(0, 0);
    private final JdbcTemplate db;
    private final ProjectRulesPort rules;
    private final AtomicBilling atomic;

    private final TokenWindows windows;
    private final boolean compact;
    private final boolean fused;
    private final io.cloudweave.common.Json json;

    private record Balance(
            long revision,
            Quota config,
            Timestamp at,
            long used,
            long daily,
            long waitUs,
            Long dbLockUs) {}

    Ledger(
            JdbcTemplate db,
            ProjectRulesPort rules,
            TokenWindows windows,
            @org.springframework.beans.factory.annotation.Value("${cw.admission.compact:true}")
                    boolean compact,
            io.cloudweave.common.Json json,
            @org.springframework.beans.factory.annotation.Value("${cw.billing.fused:true}")
                    boolean fused,
            AtomicBilling atomic) {
        this.atomic = atomic;
        this.fused = fused;
        this.json = json;
        this.windows = windows;
        this.compact = compact;
        this.db = db;
        this.rules = rules;
    }

    private Balance balance(String project) {
        if (fused) {
            long start = System.nanoTime();
            return db.queryForObject(
                    "select * from cw_meter_snapshot(?,?)",
                    (rs, n) -> {
                        String cfg = rs.getString("cfg");
                        Quota q = cfg == null ? Quota.defaults() : json.read(cfg, Quota.class);
                        long used =
                                TokenWindows.checked(
                                        windows.effective(q),
                                        rs.getLong("used"),
                                        rs.getLong("detail"));
                        return new Balance(
                                rs.getLong("rev"),
                                q,
                                rs.getTimestamp("at_time"),
                                used,
                                rs.getLong("daily"),
                                (System.nanoTime() - start) / 1000,
                                rs.getLong("wait_us"));
                    },
                    project,
                    windows.deployment().name());
        }
        long wait = rules.billingLock(project);
        // Never call Studio while a Model connection holds the project billing lock.
        var version = sync == null ? rules.current(project) : sync.local(project);
        Quota q = version.config();

        var window =
                windows.tokens(
                        project,
                        compact
                                ? null
                                : db.queryForObject("select clock_timestamp()", Timestamp.class),
                        windows.effective(q));
        var now = window.at();
        LocalDate day = now.toInstant().atZone(ZoneOffset.UTC).toLocalDate();

        long minute = window.used();
        long daily =
                q.dailyCents() == 0
                        ? 0
                        : db.queryForObject(
                                "select coalesce((select cost_nano from cw_daily_cost where"
                                        + " project=? and day=?),0)",
                                Long.class,
                                project,
                                day);
        return new Balance(version.revision(), q, now, minute, daily, wait, null);
    }

    public Reservation reserve(Request req, Reservation previous) {
        if (sync != null) sync.verify(req.project());
        if (previous == null && !atomic.compatible()) return atomic.reserve(req);
        return atomic.transactional(() -> reserveCompatible(req, previous));
    }

    private Reservation reserveCompatible(Request req, Reservation previous) {
        String project = req.project();
        long start = System.nanoTime();
        var balance = balance(project);
        Quota q = balance.config();
        var rate = q.prices().getOrDefault(req.model(), UNKNOWN);
        var now = balance.at();
        LocalDate day = now.toInstant().atZone(ZoneOffset.UTC).toLocalDate();
        long cost = rate.cost(req.input(), req.output());
        long daily = balance.daily(), minute = balance.used();
        String denial = check(q, req, rate, minute, daily, previous);
        boolean allowed = denial == null;
        var id = UUID.randomUUID();
        db.update(
                """
insert into cw_usage(id,project,run_id,origin,model,revision,decision,input_rate,output_rate,reserved_input,reserved_output,
input_tokens,output_tokens,cost_nano,basis,outcome,lock_us,created_at,db_lock_us) values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
""",
                id,
                project,
                req.runId(),
                req.origin(),
                req.model(),
                balance.revision(),
                !allowed ? denial : previous == null ? "ALLOW" : "DOWNGRADE",
                rate.input(),
                rate.output(),
                req.input(),
                req.output(),
                allowed ? req.input() : 0,
                allowed ? req.output() : 0,
                allowed ? cost : 0,
                allowed ? "RESERVED" : "NONE",
                allowed ? "PENDING" : "REJECTED",
                balance.waitUs(),
                now,
                balance.dbLockUs());
        if (allowed) adjust(project, day, cost);
        RunProbe.billing(System.nanoTime() - start);
        return new Reservation(id, req, rate, day, cost, denial, q.allowDowngrade());
    }

    static String check(
            Quota q, Request req, Quota.Rate rate, long minute, long daily, Reservation previous) {
        if (q.dailyCents() > 0 && (rate.input() == 0 || req.output() > 0 && rate.output() == 0))
            return "PRICE_MISSING";
        long cost = rate.cost(req.input(), req.output());
        if (previous != null) {
            if (!q.allowDowngrade() || !previous.downgrade()) return previous.denial();
            if ("COST_LIMIT".equals(previous.denial()) && cost >= previous.reserved())
                return "COST_LIMIT";
            if ("TPM_LIMIT".equals(previous.denial())
                    && req.input() + req.output()
                            >= previous.request().input() + previous.request().output())
                return "TPM_LIMIT";
        }
        if (minute + req.input() + req.output() > q.tpm()) return "TPM_LIMIT";
        if (q.dailyCents() > 0 && daily + cost > q.dailyNano()) return "COST_LIMIT";
        return null;
    }

    private void adjust(String project, LocalDate day, long by) {
        if (by == 0) return;
        db.update(
                """
insert into cw_daily_cost(project,day,cost_nano) values(?,?,?)
on conflict(project,day) do update set cost_nano=cw_daily_cost.cost_nano+excluded.cost_nano
""",
                project,
                day,
                by);
    }

    public void settle(
            Reservation r, int input, int output, boolean reported, boolean ok, long ms) {
        finish(r, input, output, reported ? "REPORTED" : "ESTIMATED", ok ? "OK" : "ERROR", ms);
    }

    @Override
    public void cancel(Reservation ticket, long elapsedMs, String proof) {
        // Model-local probes never cross RPC. Remote evidence is checked by InferenceMeter.
        finish(ticket, 0, 0, "NONE", "REJECTED", elapsedMs);
    }

    private void finish(Reservation r, int input, int output, String basis, String outcome, long ms) {
        if (!atomic.compatible()) {
            atomic.settle(r, input, output, basis, outcome, ms);
            return;
        }
        atomic.transactional(
                () -> {
                    settleCompatible(r, input, output, basis, outcome, ms);
                    return null;
                });
    }

    private void settleCompatible(
            Reservation r, int input, int output, String basis, String outcome, long ms) {
        long start = System.nanoTime();
        if (!fused) rules.billingLock(r.request().project());
        long cost = r.rate().cost(input, output);
        int changed =
                fused
                        ? db.queryForObject(
                                "select cw_meter_settle(?,?,?,?,?,?,?,?)",
                                Integer.class,
                                r.request().project(),
                                r.id(),
                                input,
                                output,
                                cost,
                                basis,
                                outcome,
                                ms)
                        : db.update(
                                """
update cw_usage set input_tokens=?,output_tokens=?,cost_nano=?,basis=?,outcome=?,elapsed_ms=?
where id=? and project=? and basis='RESERVED'
""",
                                input,
                                output,
                                cost,
                                basis,
                                outcome,
                                ms,
                                r.id(),
                                r.request().project());
        if (changed == 1) adjust(r.request().project(), r.day(), cost - r.reserved());
        RunProbe.billing(System.nanoTime() - start);
    }
}
