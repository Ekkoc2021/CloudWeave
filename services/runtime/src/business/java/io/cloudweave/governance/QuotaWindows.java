package io.cloudweave.governance;

import io.cloudweave.common.Fault;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.*;

/** Exact rolling reads within the Runtime admission transaction. */
@Component
@io.cloudweave.cluster.RunsOn(io.cloudweave.cluster.NodeRoles.Role.OPERATIONS)
public final class QuotaWindows {
    record Counts(long rpm, long qps) {}

    record Load(long project, long member) {}

    record Traffic(Counts counts, Load load) {}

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
    private final WindowMode deployment;

    QuotaWindows(JdbcTemplate db, @Value("${cw.quota-window:DIRECT}") WindowMode deployment) {
        this.db = db;
        this.deployment = deployment;
    }

    WindowMode effective(Quota quota) {
        return quota.windowMode() == null ? deployment : quota.windowMode();
    }

    Counts admissions(String project) {
        return counts(project, deployment);
    }

    private static Object[] args(String project, WindowMode mode) {
        return mode == WindowMode.DIRECT
                ? new Object[] {project}
                : new Object[] {project, project, mode == WindowMode.VERIFY, project};
    }

    private static Counts counts(java.sql.ResultSet row, WindowMode mode) throws java.sql.SQLException {
        return new Counts(
                checked(mode, row.getLong("rpm"), row.getLong("detail")), row.getLong("qps"));
    }

    private Counts counts(String project, WindowMode mode) {
        return db.queryForObject(
                mode == WindowMode.DIRECT ? DIRECT : ROLLING,
                (r, i) -> counts(r, mode),
                args(project, mode));
    }

    // Both aggregates return one row. No run is multiplied by the minute's admissions.
    Traffic traffic(String project, String user, WindowMode mode, boolean compact) {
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
                        + (mode == WindowMode.DIRECT ? DIRECT : ROLLING)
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

    static long checked(WindowMode mode, long summed, long detail) {
        if (summed < 0 || mode == WindowMode.VERIFY && summed != detail)
            throw new Fault(503, "WINDOW_MISMATCH", "资源统计不一致，已暂停本次准入");
        return summed;
    }

}
