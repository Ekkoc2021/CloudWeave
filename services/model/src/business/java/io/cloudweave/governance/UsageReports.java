package io.cloudweave.governance;

import io.cloudweave.common.Fault;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

import java.util.*;

/** Only Model sees raw billing rows. Group usage by task to avoid an RPC per workflow branch. */
@Service
public class UsageReports implements UsageData {
    private final JdbcTemplate db;

    public UsageReports(JdbcTemplate db) {
        this.db = db;
    }

    @Override
    public Totals totals(Batch batch) {
        var ids = batch.runs();
        if (ids == null || ids.size() > MAX_BATCH || ids.stream().anyMatch(Objects::isNull))
            throw Fault.invalid("计量任务批次无效");
        if (ids.isEmpty()) return new Totals(Map.of());
        var result = new LinkedHashMap<UUID, Bill>();
        db.query("""
                select run_id, sum(input_tokens::bigint + output_tokens),
                       count(*) filter(where basis<>'NONE'), sum(cost_nano), max(elapsed_ms),
                       max(lock_us), max(db_lock_us)
                from cw_usage where project=? and run_id=any(?::uuid[]) group by run_id
                """, row -> {
            result.put(row.getObject(1, UUID.class), new Bill(row.getLong(2), row.getLong(3), row.getLong(4),
                    row.getObject(5, Long.class), row.getObject(6, Long.class), row.getObject(7, Long.class)));
        }, batch.project(), ids.toArray(UUID[]::new));
        return new Totals(Map.copyOf(result));
    }

    @Override
    public Rows trace(Trace request) {
        var project = request.project();
        var id = request.run();
        return new Rows(
                db.queryForList(
                        """
select origin,revision,decision,reserved_input,reserved_output,input_tokens,output_tokens,basis,outcome,elapsed_ms,lock_us,created_at
from cw_usage where project=? and run_id=? order by created_at
""",
                        project,
                        id));
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Report overview(Window window) {
        var project = window.project();
        int minutes = window.minutes();
        if (!Set.of(5, 15, 60).contains(minutes)) throw Fault.invalid("仅允许 5、15、60 分钟");
        var usage =
                db.queryForMap(
                        """
select count(*) filter(where outcome<>'REJECTED') calls,
count(*) filter(where decision='DOWNGRADE') downgraded,
count(*) filter(where outcome='REJECTED') blocked,
count(*) filter(where basis='ESTIMATED') estimates,
(select count(*) from cw_usage where project=? and basis='RESERVED' and created_at<now()-interval '3 minutes') stale,
count(*) filter(where (input_rate=0 or output_rate=0 and reserved_output>0) and basis<>'NONE') unpriced,
coalesce(sum(input_tokens+output_tokens) filter(where created_at>now()-interval '60 seconds'),0) tpm,
(select coalesce(sum(cost_nano),0) from cw_daily_cost where project=? and day=(now() at time zone 'UTC')::date) daily_nano
from cw_usage where project=? and created_at>now()-?*interval '1 minute'
""",
                        project,
                        project,
                        project,
                        minutes);
        return new Report(usage,
                db.queryForList(
                        """
select run_id,origin,model,revision,decision,input_tokens,output_tokens,cost_nano,basis,outcome,elapsed_ms,created_at
from cw_usage where project=? and created_at>now()-?*interval '1 minute' order by created_at desc limit 40
""",
                        project,
                        minutes));
    }

    @Override
    public long differences(String project) {
        return db.queryForObject("""
                with edge as (select date_trunc('second',statement_timestamp())-interval '60 seconds' start_at),
                detail as (
                    select date_trunc('second',created_at) bucket,sum(input_tokens::bigint+output_tokens) amount
                    from cw_usage,edge where project=? and created_at>=start_at group by 1
                ), summary as (
                    select bucket,amount from cw_quota_second,edge
                    where project=? and metric='tokens' and bucket>=start_at
                )
                select count(*) from detail full join summary using(bucket)
                where coalesce(detail.amount,0)<>coalesce(summary.amount,0)
                """, Long.class, project, project);
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Statement statement(DateRange range) {
        var project = range.project();
        var day = range.day();
        var rows =
                db.queryForList(
                        """
select model,revision,origin,basis,input_rate,output_rate,count(*) calls,sum(input_tokens) input_tokens,
sum(output_tokens) output_tokens,sum(cost_nano) cost_nano
from cw_usage where project=? and created_at>=?::date::timestamp at time zone 'UTC'
and created_at<?::date::timestamp at time zone 'UTC' and basis<>'NONE'
group by model,revision,origin,basis,input_rate,output_rate order by model,revision,origin,basis
""",
                        project,
                        day,
                        day.plusDays(1));
        long total = rows.stream().mapToLong(r -> ((Number) r.get("cost_nano")).longValue()).sum();
        long recorded =
                db.queryForObject(
                        "select coalesce((select cost_nano from cw_daily_cost where project=? and"
                                + " day=?),0)",
                        Long.class,
                        project,
                        day);
        return new Statement(Map.of(
                "day",
                day,
                "entries",
                rows,
                "ledgerNano",
                total,
                "counterNano",
                recorded,
                "differenceNano",
                total - recorded));
    }
}
