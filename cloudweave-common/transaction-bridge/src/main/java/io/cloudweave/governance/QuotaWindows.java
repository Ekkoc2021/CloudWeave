package io.cloudweave.governance;

import io.cloudweave.common.Fault;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.util.*;

/** Exact rolling reads within the existing project or billing transaction. */
@Component
@io.cloudweave.cluster.RunsOn(io.cloudweave.cluster.NodeRoles.Role.OPERATIONS)
public final class QuotaWindows {
    public enum Mode {
        DIRECT,
        VERIFY,
        SECOND
    }

    record Counts(long rpm, long qps) {}

    record Load(long project, long member) {}

    record Traffic(Counts counts, Load load) {}

    record Tokens(Timestamp at, long used) {}

    private static final String DIRECT =
            """
select count(*) rpm, count(*) filter(where created_at>statement_timestamp()-interval '1 second') qps,
       null::bigint detail
from cw_admission where project=? and decision='ALLOW'
  and created_at>statement_timestamp()-interval '60 seconds'
""";
    private static final String ROLLING =
            """
select cw_quota_window(?,'requests',statement_timestamp()-interval '60 seconds') rpm,
    (select count(*) from cw_admission where project=? and decision='ALLOW'
     and created_at>statement_timestamp()-interval '1 second') qps,
    case when ? then (select count(*) from cw_admission where project=? and decision='ALLOW'
        and created_at>statement_timestamp()-interval '60 seconds') end detail
""";
    private static final String LIVE =
            """
select count(*) live,count(*) filter(where actor=?) member from
(select actor from cw_run where project=? and status in ('queued','running')
union all select actor from cw_admission where project=? and lease_until>statement_timestamp()) active
""";

    private final JdbcTemplate db;
    private final Mode deployment;

    QuotaWindows(JdbcTemplate db, @Value("${cw.quota-window:DIRECT}") Mode deployment) {
        this.db = db;
        this.deployment = deployment;
    }

    Mode effective(Quota quota) {
        return quota.windowMode() == null ? deployment : quota.windowMode();
    }

    Counts admissions(String project) {
        return counts(project, deployment);
    }

    private static Object[] args(String project, Mode mode) {
        return mode == Mode.DIRECT
                ? new Object[] {project}
                : new Object[] {project, project, mode == Mode.VERIFY, project};
    }

    private static Counts counts(java.sql.ResultSet row, Mode mode) throws java.sql.SQLException {
        return new Counts(
                checked(mode, row.getLong("rpm"), row.getLong("detail")), row.getLong("qps"));
    }

    private Counts counts(String project, Mode mode) {
        return db.queryForObject(
                mode == Mode.DIRECT ? DIRECT : ROLLING,
                (r, i) -> counts(r, mode),
                args(project, mode));
    }

    // Both aggregates return one row. No run is multiplied by the minute's admissions.
    Traffic traffic(String project, String user, Mode mode, boolean compact) {
        if (!compact) {
            Counts totals = counts(project, mode);
            Load active =
                    db.queryForObject(
                            LIVE,
                            (r, i) -> new Load(r.getLong(1), r.getLong(2)),
                            user,
                            project,
                            project);
            return new Traffic(totals, active);
        }
        String sql =
                "select * from ("
                        + (mode == Mode.DIRECT ? DIRECT : ROLLING)
                        + ") totals cross join ("
                        + LIVE
                        + ") capacity";
        var params = new ArrayList<>(Arrays.asList(args(project, mode)));
        Collections.addAll(params, user, project, project);
        return db.queryForObject(
                sql,
                (r, i) ->
                        new Traffic(
                                counts(r, mode), new Load(r.getLong("live"), r.getLong("member"))),
                params.toArray());
    }

    long tokens(String project, Timestamp now) {
        return tokens(project, now, deployment).used();
    }

    // Use the same database timestamp for the sliding window, the UTC day and the reservation.
    Tokens tokens(String project, Timestamp now, Mode mode) {
        String query =
                mode == Mode.DIRECT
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
                mode == Mode.DIRECT
                        ? new Object[] {now, project}
                        : new Object[] {now, project, mode == Mode.VERIFY, project});
    }

    Mode deployment() {
        return deployment;
    }

    static long checked(Mode mode, long summed, long detail) {
        if (summed < 0 || mode == Mode.VERIFY && summed != detail)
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
