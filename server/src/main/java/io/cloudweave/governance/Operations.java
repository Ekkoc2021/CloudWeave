package io.cloudweave.governance;

import io.cloudweave.common.*;
import io.cloudweave.resilience.CircuitBreaker;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

import java.time.*;
import java.util.*;

@Service
public class Operations {
    private final JdbcTemplate db;
    private final ProjectRules rules;
    private final CircuitBreaker breaker;
    private final int ceiling;

    public Operations(
            JdbcTemplate db,
            ProjectRules rules,
            CircuitBreaker breaker,
            @org.springframework.beans.factory.annotation.Value("${cw.project-limit:12}")
                    int ceiling) {
        this.ceiling = ceiling;
        this.db = db;
        this.rules = rules;
        this.breaker = breaker;
    }

    public Map<String, Object> trace(String project, UUID id) {
        var trace =
                db.queryForMap(
                        """
select r.id,r.agent_key,r.status,r.created_at,r.started_at,r.finished_at,a.revision,a.lock_us,
round(1000*extract(epoch from r.started_at-r.created_at),3) as queue_ms,
round(1000*extract(epoch from r.finished_at-r.created_at),3) as total_ms,r.error->>'code' as failure
from cw_run r left join cw_admission a using(id,project)
where r.project=? and r.id=? and r.forgotten_at is null
""",
                        project,
                        id);
        trace.put(
                "steps",
                db.queryForList(
                        """
with timeline as (
    select seq,kind,data->>'kind' as stage,data->>'pressure' as pressure,created_at,
           lead(case when kind='tool.returned' then data->>'name' end) over(order by seq) as returned
    from cw_event where run_id=?
    and kind in ('step.started','tool.returned','run.started','run.completed','run.failed','run.cancelled')
)
select seq,kind,stage,pressure,created_at,case when stage='tool' then returned end as returned_tool,
round(1000*extract(epoch from lead(created_at) over(order by seq)-created_at),3) as stage_ms
from timeline where kind<>'tool.returned' order by seq
""",
                        id));
        trace.put(
                "attempts",
                db.queryForList(
                        """
select attempt,outcome,duration_ms,created_at from cw_attempt where run_id=? order by id
""",
                        id));
        trace.put(
                "usage",
                db.queryForList(
                        """
select origin,revision,decision,reserved_input,reserved_output,input_tokens,output_tokens,basis,outcome,elapsed_ms,lock_us,created_at
from cw_usage where project=? and run_id=? order by created_at
""",
                        project,
                        id));
        return trace;
    }

    static long n(Map<String, Object> row, String key) {
        return row.get(key) == null ? 0 : ((Number) row.get(key)).longValue();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Map<String, Object> overview(String project, int minutes) {
        if (!Set.of(5, 15, 60).contains(minutes)) throw Fault.invalid("可选择 5、15、60 分钟");
        var version = rules.current(project);
        var q = version.config();
        var result = new LinkedHashMap<String, Object>();
        var traffic =
                db.queryForMap(
                        """
select count(*) requests,count(*) filter(where decision<>'ALLOW') rejected,
count(*) filter(where kind='SEARCH') searches,
count(*) filter(where decision='ALLOW' and created_at>now()-interval '1 minute') rpm,
count(*) filter(where decision='ALLOW' and created_at>now()-interval '1 second') qps
from cw_admission where project=? and created_at>now()-?*interval '1 minute'
""",
                        project,
                        minutes);
        var runs =
                db.queryForMap(
                        """
select count(*) runs,count(*) filter(where status='failed') failures,
percentile_disc(.5) within group(order by ms) p50,
percentile_disc(.95) within group(order by ms) p95,
percentile_disc(.99) within group(order by ms) p99,
percentile_disc(.95) within group(order by queue_ms) queue_p95,
percentile_disc(.95) within group(order by lock_us) lock_p95_us
from (select r.status,ceil(1000*extract(epoch from finished_at-r.created_at)) ms,
ceil(1000*extract(epoch from started_at-r.created_at)) queue_ms,a.lock_us
from cw_run r left join cw_admission a using(id,project)
where r.project=? and r.created_at>now()-?*interval '1 minute') s
""",
                        project,
                        minutes);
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
        var load =
                db.queryForMap(
                        """
select count(*) filter(where status='queued') queued,count(*) filter(where status='running') running,
(select count(*) from cw_admission where project=? and lease_until>now()) searches
from cw_run where project=? and status in ('queued','running')
""",
                        project,
                        project);
        load.put("limit", Math.min(ceiling, q.concurrent()));
        result.put("load", load);
        var circuits = breaker.list(project);
        var alerts = new ArrayList<String>();
        if (n(load, "running") + n(load, "queued") + n(load, "searches") >= n(load, "limit"))
            alerts.add("项目在途额度已满");
        if (n(traffic, "rejected") > 0) alerts.add("入口发生限流");
        if (n(runs, "p99") >= q.p99Ms()) alerts.add("运行 P99 超过阈值");
        if (n(usage, "tpm") * 100 >= q.tpm() * (long) q.alertPercent()) alerts.add("分钟 Token 水位过高");
        if (q.dailyCents() > 0 && n(usage, "daily_nano") * 100 >= q.dailyNano() * q.alertPercent())
            alerts.add("今日费用达到预警水位");
        if (n(usage, "blocked") > 0) alerts.add("模型调用被预算或费率拦截");
        if (n(usage, "stale") > 0) alerts.add("存在超过三分钟的预留，请对账");
        if (n(usage, "unpriced") > 0) alerts.add("存在未定价用量，合计费用不完整");
        if (circuits.stream()
                .anyMatch(c -> c.openUntil() != null && c.openUntil().isAfter(Instant.now())))
            alerts.add("存在冷却中的线路");
        result.put("minutes", minutes);
        result.put("revision", version.revision());
        result.put("traffic", traffic);
        result.put("runs", runs);
        result.put("usage", usage);
        result.put("alerts", alerts);
        result.put("circuits", circuits);
        result.put(
                "recent",
                db.queryForList(
                        """
select run_id,origin,model,revision,decision,input_tokens,output_tokens,cost_nano,basis,outcome,elapsed_ms,created_at
from cw_usage where project=? and created_at>now()-?*interval '1 minute' order by created_at desc limit 40
""",
                        project,
                        minutes));
        result.put(
                "reasons",
                db.queryForList(
                        """
select outcome,count(*) occurrences from cw_attempt a join cw_run r on a.run_id=r.id
where r.project=? and a.created_at>now()-?*interval '1 minute' group by outcome order by outcome
""",
                        project,
                        minutes));
        return result;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Map<String, Object> statement(String project, LocalDate day) {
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
        long total = rows.stream().mapToLong(r -> n(r, "cost_nano")).sum();
        long recorded =
                db.queryForObject(
                        "select coalesce((select cost_nano from cw_daily_cost where project=? and"
                                + " day=?),0)",
                        Long.class,
                        project,
                        day);
        return Map.of(
                "day",
                day,
                "entries",
                rows,
                "ledgerNano",
                total,
                "counterNano",
                recorded,
                "differenceNano",
                total - recorded);
    }
}
