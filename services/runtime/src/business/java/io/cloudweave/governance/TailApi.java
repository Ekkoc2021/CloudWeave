package io.cloudweave.governance;

import io.cloudweave.identity.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
record TailApi(JdbcTemplate db, Identities identities, UsageData usage) {
    /** Rank only a bounded window. Do not return account, prompt, model or output data. */
    @GetMapping("/admin/governance/tails")
    List<Map<String, Object>> slowest(@Caller Actor a) {
        a.manage();
        identities.fresh(a);
        var rows = db.queryForList(
                """
    with recent as materialized (
        select id,created_at,started_at,finished_at,worker_metrics from cw_run
        where project=? and status='completed' order by created_at desc limit 500
    ), slow as (
        select * from recent order by finished_at-created_at desc limit 20
    )
    select r.id,round(extract(epoch from r.started_at-r.created_at)*1000,1) queue_ms,
        round(extract(epoch from r.finished_at-r.started_at)*1000,1) execution_ms,
        a.lock_us admission_us,
        (worker_metrics->>'maxAcquireUs')::bigint acquire_us,
        (worker_metrics->>'maxBillingUs')::bigint billing_us,
        case worker_metrics->>'peakIsReserve' when '1' then 'reserve' when '0' then 'settle' end peak_phase,
        (worker_metrics->>'peakLockUs')::bigint peak_lock_us,
        (worker_metrics->>'peakServerUs')::bigint peak_server_us,
        (worker_metrics->>'peakFinishUs')::bigint peak_finish_us,
        (worker_metrics->>'gcMs')::bigint gc_ms,
(worker_metrics->>'reservePeakLockUs')::bigint reserve_lock_us,
(worker_metrics->>'settlePeakLockUs')::bigint settle_lock_us,
(worker_metrics->>'reservePeakExtraUs')::bigint reserve_extra_us,
(worker_metrics->>'settlePeakExtraUs')::bigint settle_extra_us,
(worker_metrics->>'settleCommitUs')::bigint settle_commit_us,
(worker_metrics->>'reserveCommitUs')::bigint reserve_commit_us
    from slow r left join cw_admission a on a.id=r.id and a.project=?
    order by r.finished_at-r.created_at desc
""",
                a.project(), a.project());
        if (rows.isEmpty()) return rows;
        var ids = new LinkedHashSet<UUID>();
        rows.forEach(row -> ids.add((UUID) row.get("id")));
        var totals = usage.totals(new UsageData.Batch(a.project(), ids)).bills();
        for (var row : rows) {
            var bill = totals.getOrDefault(row.get("id"), UsageData.Bill.EMPTY);
            row.put("db_us", bill.dbUs());
            row.put("service_ms", bill.serviceMs());
            row.put("reserve_us", bill.reserveUs());
        }
        return rows;
    }
}
