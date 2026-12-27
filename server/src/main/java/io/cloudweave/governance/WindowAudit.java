package io.cloudweave.governance;

import io.cloudweave.common.Fault;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;

/** Compare every bucket that can affect a live window. All inputs share one statement snapshot. */
@Component
final class WindowAudit {
    record Result(Instant measuredAt, long requestDifferences, long tokenDifferences) {
        boolean consistent() {
            return requestDifferences == 0 && tokenDifferences == 0;
        }
    }

    private final JdbcTemplate db;

    WindowAudit(JdbcTemplate db) {
        this.db = db;
    }

    Result inspect(String project) {
        return db.queryForObject(
                """
with edge as (select date_trunc('second',statement_timestamp())-interval '60 seconds' first_bucket),
detail as (
  select 'requests' metric,date_trunc('second',created_at) bucket,count(*) amount
  from cw_admission,edge where project=? and decision='ALLOW' and created_at>=first_bucket group by 2
  union all
  select 'tokens',date_trunc('second',created_at),sum(input_tokens::bigint+output_tokens)
  from cw_usage,edge where project=? and created_at>=first_bucket group by 2
), summary as (
  select metric,bucket,amount from cw_quota_second,edge where project=? and bucket>=first_bucket
)
select statement_timestamp(), count(*) filter(where metric='requests'),
       count(*) filter(where metric='tokens')
from detail full join summary using(metric,bucket)
where coalesce(detail.amount,0)<>coalesce(summary.amount,0)
""",
                (r, i) -> new Result(r.getTimestamp(1).toInstant(), r.getLong(2), r.getLong(3)),
                project,
                project,
                project);
    }

    // Caller holds both writer locks. DIRECT must remain available as a recovery path.
    void requireConsistent(String project) {
        if (!inspect(project).consistent())
            throw new Fault(503, "WINDOW_MISMATCH", "滚动配额分桶不一致，禁止切换秒汇总");
    }
}
