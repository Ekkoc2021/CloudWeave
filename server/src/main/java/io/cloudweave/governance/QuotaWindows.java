package io.cloudweave.governance;

import io.cloudweave.common.Fault;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;

/**
 * Read exact rolling limits under the caller's existing project or billing lock. No client clocks,
 * process-local credit, approximate counters or extra network hops.
 */
@Component
final class QuotaWindows {
    enum Mode {
        DIRECT,
        VERIFY,
        SECOND
    }

    record Counts(long rpm, long qps) {}

    private final JdbcTemplate db;
    private final Mode mode;

    QuotaWindows(JdbcTemplate db, @Value("${cw.quota-window:DIRECT}") Mode mode) {
        this.db = db;
        this.mode = mode;
    }

    Counts admissions(String project) {
        // Direct mode retains the previous single-scan implementation.
        if (mode == Mode.DIRECT)
            return db.queryForObject(
                    """
select count(*),count(*) filter(where created_at>statement_timestamp()-interval '1 second')
from cw_admission where project=? and created_at>statement_timestamp()-interval '60 seconds'
and decision='ALLOW'
""",
                    (r, i) -> new Counts(r.getLong(1), r.getLong(2)),
                    project);
        return db.queryForObject(
                """
select cw_quota_window(?,'requests',statement_timestamp()-interval '60 seconds'),
    (select count(*) from cw_admission where project=? and decision='ALLOW'
      and created_at>statement_timestamp()-interval '1 second'),
    case when ? then (select count(*) from cw_admission where project=? and decision='ALLOW'
        and created_at>statement_timestamp()-interval '60 seconds') end
""",
                (r, i) -> new Counts(checked(r.getLong(1), r.getLong(3)), r.getLong(2)),
                project,
                project,
                mode == Mode.VERIFY,
                project);
    }

    long tokens(String project, Timestamp now) {
        if (mode == Mode.DIRECT)
            return db.queryForObject(
                    """
                    select coalesce(sum(input_tokens::bigint+output_tokens),0) from cw_usage
                    where project=? and created_at>?::timestamptz-interval '60 seconds'
                    """,
                    Long.class,
                    project,
                    now);
        return db.queryForObject(
                """
select cw_quota_window(?,'tokens',?::timestamptz-interval '60 seconds'),
    case when ? then (select coalesce(sum(input_tokens::bigint+output_tokens),0)
        from cw_usage where project=? and created_at>?::timestamptz-interval '60 seconds') end
""",
                (r, i) -> checked(r.getLong(1), r.getLong(2)),
                project,
                now,
                mode == Mode.VERIFY,
                project,
                now);
    }

    private long checked(long summed, long direct) {
        if (summed < 0 || (mode == Mode.VERIFY && summed != direct))
            throw new Fault(503, "WINDOW_MISMATCH", "资源统计不一致，已暂停本次准入");
        return summed;
    }

    @Scheduled(fixedDelay = 60000)
    public void prune() {
        db.update(
                """
                delete from cw_quota_second where (project,metric,bucket) in (
                    select project,metric,bucket from cw_quota_second
                    where bucket<statement_timestamp()-interval '10 minutes'
                    order by bucket limit 5000 for update skip locked)
                """);
    }
}
