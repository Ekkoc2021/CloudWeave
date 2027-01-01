package io.cloudweave.governance;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
record LegacyRequests(JdbcTemplate db) implements WindowAudit.Requests {
    @Override
    public long differences(String project) {
        return db.queryForObject("""
                with edge as (select date_trunc('second',statement_timestamp())-interval '60 seconds' start_at),
                detail as (
                    select date_trunc('second',created_at) bucket, count(*) amount from cw_admission,edge
                    where project=? and decision='ALLOW' and created_at>=start_at group by 1
                ), summary as (
                    select bucket,amount from cw_quota_second,edge
                    where project=? and metric='requests' and bucket>=start_at
                )
                select count(*) from detail full join summary using(bucket)
                where coalesce(detail.amount,0)<>coalesce(summary.amount,0)
                """, Long.class, project, project);
    }
}
