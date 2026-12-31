package io.cloudweave.evaluation;

import io.cloudweave.identity.*;
import io.cloudweave.production.Drain;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;

/**
 * Age only advisory study summaries. Admission evidence and audit records have distinct lifetimes.
 */
@RestController
@io.cloudweave.cluster.RunsOn(io.cloudweave.cluster.NodeRoles.Role.EVAL)
class StudyArchive {
    record Bucket(LocalDate month, int phase, String kind, long total, long passed) {}

    record History(boolean enabled, int hotDays, int coldMonths, List<Bucket> buckets) {}

    record Cycle(int groups, int expired) {}

    private final JdbcTemplate db;
    private final EvaluationService evaluation;
    private final Drain drain;
    private final int hotDays, coldMonths, batch;
    private final boolean enabled;

    StudyArchive(
            JdbcTemplate db,
            EvaluationService evaluation,
            Drain drain,
            @Value("${cw.evaluation.archive-enabled:false}") boolean enabled,
            @Value("${cw.evaluation.study-hot-days:90}") int hotDays,
            @Value("${cw.evaluation.study-cold-months:24}") int coldMonths,
            @Value("${cw.evaluation.archive-batch:200}") int batch) {
        if (hotDays < 7
                || hotDays > 3650
                || coldMonths < 1
                || coldMonths > 240
                || batch < 1
                || batch > 1000)
            throw new IllegalArgumentException("专项保留期应为 7–3650 天，月报再保留 1–240 个月，单批 1–1000");
        this.db = db;
        this.evaluation = evaluation;
        this.drain = drain;
        this.enabled = enabled;
        this.hotDays = hotDays;
        this.coldMonths = coldMonths;
        this.batch = batch;
    }

    @GetMapping("/admin/evaluations/studies/archive")
    public History history(@Caller Actor actor) {
        evaluation.check(actor);
        return new History(
                enabled,
                hotDays,
                coldMonths,
                db.query(
                        """
                        select month,phase,kind,total,passed from cw_eval_month
                        where project=? and client=? and actor=?
                        order by month desc,phase,kind limit 240
                        """,
                        (r, n) ->
                                new Bucket(
                                        r.getObject(1, LocalDate.class),
                                        r.getInt(2),
                                        r.getString(3),
                                        r.getLong(4),
                                        r.getLong(5)),
                        actor.project(),
                        actor.client(),
                        actor.user()));
    }

    @Scheduled(
            fixedDelayString = "${cw.evaluation.archive-ms:600000}",
            initialDelayString = "${cw.evaluation.archive-ms:600000}")
    @Transactional(timeout = 12)
    public void compact() {
        if (!enabled || !drain.acquire()) return;
        try {
            rollup(db, hotDays, coldMonths, batch);
        } finally {
            drain.release();
        }
    }

    // DELETE RETURNING and UPSERT form a single statement. A failed aggregation rolls back the
    // removal.
    static Cycle rollup(JdbcTemplate db, int days, int months, int limit) {
        int groups =
                db.update(
                        """
with selected as (
  select id from cw_eval_study where created_at < now()-make_interval(days=>?)
  order by created_at,id limit ? for update skip locked
), moved as (
  delete from cw_eval_study s using selected t where s.id=t.id
  returning date_trunc('month',s.created_at at time zone 'UTC')::date as month,
            s.project,s.client,s.actor,s.phase,s.kind,s.passed
)
insert into cw_eval_month(month,project,client,actor,phase,kind,total,passed)
select month,project,client,actor,phase,kind,count(*),count(*) filter(where passed)
from moved group by 1,2,3,4,5,6 order by 1,2,3,4,5,6
on conflict(month,project,client,actor,phase,kind) do update
set total=cw_eval_month.total+excluded.total,passed=cw_eval_month.passed+excluded.passed
""",
                        days,
                        limit);
        int expired =
                db.update(
                        """
delete from cw_eval_month where ctid in (
  select ctid from cw_eval_month where month <
   date_trunc('month',(now() at time zone 'UTC')-make_interval(days=>?,months=>?))
   order by month,project,client,actor,phase,kind limit ? for update skip locked)
""",
                        days,
                        months,
                        limit);
        return new Cycle(groups, expired);
    }
}
