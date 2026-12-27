package io.cloudweave.governance;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;

/**
 * Each transaction ends before the next network request. Price and UTC day are fixed at
 * reservation.
 */
@Service
public class Ledger {
    public record Request(
            String project, UUID runId, String origin, String model, int input, int output) {}

    public record Reservation(
            UUID id,
            Request request,
            Quota.Rate rate,
            LocalDate day,
            long reserved,
            String denial,
            boolean downgrade) {}

    private static final Quota.Rate UNKNOWN = new Quota.Rate(0, 0);
    private final JdbcTemplate db;
    private final ProjectRules rules;

    private final QuotaWindows windows;
    private final boolean compact;

    Ledger(
            JdbcTemplate db,
            ProjectRules rules,
            QuotaWindows windows,
            @org.springframework.beans.factory.annotation.Value("${cw.admission.compact:true}")
                    boolean compact) {
        this.windows = windows;
        this.compact = compact;
        this.db = db;
        this.rules = rules;
    }

    @Transactional
    public Reservation reserve(Request req, Reservation previous) {
        String project = req.project();
        long wait = rules.billingLock(project);
        var version = rules.current(project);
        Quota q = version.config();
        var rate = q.prices().getOrDefault(req.model(), UNKNOWN);
        var window =
                windows.tokens(
                        project,
                        compact
                                ? null
                                : db.queryForObject("select clock_timestamp()", Timestamp.class),
                        windows.effective(q));
        var now = window.at();
        LocalDate day = now.toInstant().atZone(ZoneOffset.UTC).toLocalDate();
        long cost = rate.cost(req.input(), req.output());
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
        String denial = check(q, req, rate, minute, daily, previous);
        boolean allowed = denial == null;
        var id = UUID.randomUUID();
        db.update(
                """
insert into cw_usage(id,project,run_id,origin,model,revision,decision,input_rate,output_rate,reserved_input,reserved_output,
input_tokens,output_tokens,cost_nano,basis,outcome,lock_us,created_at) values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
""",
                id,
                project,
                req.runId(),
                req.origin(),
                req.model(),
                version.revision(),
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
                wait,
                now);
        if (allowed) adjust(project, day, cost);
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

    @Transactional
    public void settle(
            Reservation r, int input, int output, boolean reported, boolean ok, long ms) {
        rules.billingLock(r.request().project());
        long cost = r.rate().cost(input, output);
        int changed =
                db.update(
                        """
update cw_usage set input_tokens=?,output_tokens=?,cost_nano=?,basis=?,outcome=?,elapsed_ms=?
where id=? and project=? and basis='RESERVED'
""",
                        input,
                        output,
                        cost,
                        reported ? "REPORTED" : "ESTIMATED",
                        ok ? "OK" : "ERROR",
                        ms,
                        r.id(),
                        r.request().project());
        if (changed == 1) adjust(r.request().project(), r.day(), cost - r.reserved());
    }
}
