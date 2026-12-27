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
    private final ProjectRules rules;
    private final JdbcTemplate db;
    private final int ceiling, global;

    public Admission(
            ProjectRules rules,
            JdbcTemplate db,
            @Value("${cw.project-limit:12}") int ceiling,
            @Value("${cw.cluster-limit:256}") int global) {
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
        var window =
                db.queryForMap(
                        """
select count(*) rpm,count(*) filter(where created_at>statement_timestamp()-interval '1 second') qps
from cw_admission where project=? and created_at>statement_timestamp()-interval '60 seconds' and decision='ALLOW'
""",
                        a.project());
        if (((Number) window.get("qps")).intValue() >= q.qps()) throw reject("QPS_LIMIT");
        if (((Number) window.get("rpm")).intValue() >= q.rpm()) throw reject("RPM_LIMIT");
        var count =
                db.queryForMap(
                        """
select count(*) live,count(*) filter(where actor=?) member from
(select actor from cw_run where project=? and status in ('queued','running')
union all select actor from cw_admission where project=? and lease_until>statement_timestamp()) live
""",
                        a.user(),
                        a.project(),
                        a.project());
        if (((Number) count.get("live")).intValue() >= Math.min(q.concurrent(), ceiling)
                || ((Number) count.get("member")).intValue() >= a.maxInFlight())
            throw reject("RATE_LIMITED");
        db.query(
                "select pg_advisory_xact_lock(hashtextextended('cw.cluster.admission',0))",
                rs -> {});
        if (db.queryForObject(
                        """
                        select (select count(*) from cw_run where status in ('queued','running'))+
                        (select count(*) from cw_admission where lease_until>statement_timestamp())
                        """,
                        Long.class)
                >= global) throw reject("CLUSTER_LIMIT");
        db.update(
                """
insert into cw_admission(id,project,actor,kind,decision,revision,lock_us,lease_until)
values(?,?,?,?,'ALLOW',?,?,case when ? then clock_timestamp()+interval '180 seconds' end)
""",
                id,
                a.project(),
                a.user(),
                search ? "SEARCH" : "RUN",
                v.revision(),
                wait,
                search);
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
