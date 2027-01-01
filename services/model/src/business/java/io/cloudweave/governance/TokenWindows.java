package io.cloudweave.governance;

import io.cloudweave.common.Fault;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.util.*;

/** Exact rolling reads within the model billing transaction. */
@Component
@io.cloudweave.cluster.RunsOn(io.cloudweave.cluster.NodeRoles.Role.OPERATIONS)
public final class TokenWindows {
    record Tokens(Timestamp at, long used) {}

    private final JdbcTemplate db;
    private final WindowMode deployment;

    TokenWindows(JdbcTemplate db, @Value("${cw.quota-window:DIRECT}") WindowMode deployment) {
        this.db = db;
        this.deployment = deployment;
    }

    WindowMode effective(Quota quota) {
        return quota.windowMode() == null ? deployment : quota.windowMode();
    }

    long tokens(String project, Timestamp now) {
        return tokens(project, now, deployment).used();
    }

    // Use the same database timestamp for the sliding window, the UTC day and the reservation.
    Tokens tokens(String project, Timestamp now, WindowMode mode) {
        String query =
                mode == WindowMode.DIRECT
                        ? """
select at_time, (select coalesce(sum(input_tokens::bigint+output_tokens),0) from cw_usage
    where project=? and created_at>at_time-interval '60 seconds') used, null::bigint detail
from instant
"""
                        : """
select at_time, cw_quota_window(?,'tokens',at_time-interval '60 seconds') used,
  case when ? then (select coalesce(sum(input_tokens::bigint+output_tokens),0)
    from cw_usage where project=? and created_at>at_time-interval '60 seconds') end detail
from instant
""";
        return db.queryForObject(
                "with instant as (select coalesce(?::timestamptz,statement_timestamp()) at_time) "
                        + query,
                (r, i) -> new Tokens(r.getTimestamp(1), checked(mode, r.getLong(2), r.getLong(3))),
                mode == WindowMode.DIRECT
                        ? new Object[] {now, project}
                        : new Object[] {now, project, mode == WindowMode.VERIFY, project});
    }

    WindowMode deployment() {
        return deployment;
    }

    static long checked(WindowMode mode, long summed, long detail) {
        if (summed < 0 || mode == WindowMode.VERIFY && summed != detail)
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
