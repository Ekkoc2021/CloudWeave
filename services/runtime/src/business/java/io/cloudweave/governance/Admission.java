package io.cloudweave.governance;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
public class Admission {
    private final ProjectRulesPort rules;
    private final JdbcTemplate db;
    private final int ceiling, global;

    private final QuotaWindows windows;
    private final boolean compact;

    Admission(
            QuotaWindows windows,
            ProjectRulesPort rules,
            JdbcTemplate db,
            @Value("${cw.project-limit:12}") int ceiling,
            @Value("${cw.cluster-limit:256}") int global,
            @Value("${cw.admission.compact:true}") boolean compact) {
        this.compact = compact;
        this.windows = windows;
        this.rules = rules;
        this.db = db;
        this.ceiling = ceiling;
        this.global = global;
    }

    public long lock(Actor a) {
        return rules.lock(a.project());
    }

    public static Fault reject(String code) {
        return new Fault(429, code, "项目、成员或集群资源达到上限");
    }

    // The caller already owns the project lock. Serialize the cluster slot only at the last step.
    public Quota admit(Actor a, UUID id, UUID conversation, boolean search, long wait) {
        var v = rules.current(a.project());
        var q = v.config();
        if (conversation != null
                && q.sessionMinutes() > 0
                && Boolean.TRUE.equals(
                        db.queryForObject(
                                """
select max(coalesce(finished_at,started_at,created_at)) < clock_timestamp()-?*interval '1 minute'
from cw_run where conversation_id=?
""",
                                Boolean.class,
                                q.sessionMinutes(),
                                conversation)))
            throw new Fault(409, "SESSION_EXPIRED", "会话已过期，请开始新会话");
        var traffic = windows.traffic(a.project(), a.user(), windows.effective(q), compact);
        var window = traffic.counts();
        if (window.qps() >= q.qps()) throw reject("QPS_LIMIT");
        if (window.rpm() >= q.rpm()) throw reject("RPM_LIMIT");
        if (traffic.load().project() >= Math.min(q.concurrent(), ceiling)
                || traffic.load().member() >= a.maxInFlight()) throw reject("RATE_LIMITED");
        db.query(
                "select pg_advisory_xact_lock(hashtextextended('cw.cluster.admission',0))",
                rs -> {});
        // Take a fresh snapshot AFTER the lock statement. A single CTE that waits for the lock
        // would retain a snapshot taken before the previous allocator committed.
        String occupancy =
                """
                (select count(*) from cw_run where status in ('queued','running'))+
                (select count(*) from cw_admission where lease_until>statement_timestamp())
                """;
        if (!compact && db.queryForObject("select " + occupancy, Long.class) >= global)
            throw reject("CLUSTER_LIMIT");
        String insert =
                """
insert into cw_admission(id,project,actor,kind,decision,revision,lock_us,lease_until)
select ?::uuid,?,?,?,'ALLOW',?,?,case when ? then clock_timestamp()+interval '180 seconds' end
""";
        var args =
                new ArrayList<Object>(
                        List.of(
                                id,
                                a.project(),
                                a.user(),
                                search ? "SEARCH" : "RUN",
                                v.revision(),
                                wait,
                                search));
        if (compact) {
            insert += " where " + occupancy + " < ?";
            args.add(global);
        }
        if (db.update(insert, args.toArray()) != 1) throw reject("CLUSTER_LIMIT");
        return q;
    }

    @Transactional
    public UUID search(Actor a) {
        UUID id = UUID.randomUUID();
        admit(a, id, null, true, lock(a));
        return id;
    }

    public void release(UUID id) {
        db.update("update cw_admission set lease_until=null where id=?", id);
    }

    // Called after admission rollback, never inside the rejected transaction.
    public void denied(Actor a, String kind, Fault f) {
        if (f.status != 429) return;
        db.update(
                "insert into cw_admission(id,project,actor,kind,decision,revision,lock_us)"
                        + " values(?,?,?,?,?,0,0)",
                UUID.randomUUID(),
                a.project(),
                a.user(),
                kind,
                f.code);
    }
}
