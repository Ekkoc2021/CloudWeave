package io.cloudweave.evaluation;

import io.cloudweave.common.*;
import io.cloudweave.evaluation.AlertScoring.Spec;
import io.cloudweave.evaluation.ContinuousEvaluation.Grant;
import io.cloudweave.identity.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.*;
import java.time.Instant;
import java.util.*;

@Service
class AlertMonitoring {
    record Rule(UUID id, Spec spec, String state, Instant quietUntil, int attempts) {}

    record Watch(Rule rule, Grant owner, Instant due) {}

    record Scan(UUID alert, boolean duplicate) {}

    private final EvaluationService service;
    private final EvalStore store;
    private final Audit audit;
    private final JdbcTemplate db;
    private final QualityLoop quality;

    AlertMonitoring(
            EvaluationService service, EvalStore store, Audit audit, JdbcTemplate db, QualityLoop quality) {
        this.quality = quality;
        this.service = service;
        this.store = store;
        this.audit = audit;
        this.db = db;
    }

    private static Instant time(ResultSet r, String col) throws SQLException {
        var t = r.getTimestamp(col);
        return t == null ? null : t.toInstant();
    }

    static Spec spec(ResultSet r) throws SQLException {
        return new Spec(
                r.getObject("baseline", UUID.class),
                r.getString("metric"),
                r.getDouble("min_score"),
                r.getDouble("max_drop"),
                r.getInt("quiet_minutes"),
                r.getBoolean("inbox"));
    }

    private static Watch row(ResultSet r, int ignored) throws SQLException {
        return new Watch(
                new Rule(
                        r.getObject("id", UUID.class),
                        spec(r),
                        r.getString("state"),
                        time(r, "quiet_until"),
                        r.getInt("attempts")),
                new Grant(
                        r.getString("project"),
                        r.getString("client"),
                        r.getString("actor"),
                        time(r, "auth_until")),
                time(r, "due"));
    }

    List<Rule> rules(Actor a, int offset) {
        return db
                .query(
                        """
                        select * from cw_eval_alert_rule where project=? and client=? and actor=?
                        order by created_at desc,id limit 50 offset ?
                        """,
                        AlertMonitoring::row,
                        a.project(),
                        a.client(),
                        a.user(),
                        offset)
                .stream()
                .map(Watch::rule)
                .toList();
    }

    @Transactional
    public Rule create(Actor a, Spec spec) {
        service.check(a);
        spec.check();
        var base = store.job(a, spec.baseline(), false);
        if (!base.complete()) throw Fault.conflict("请选择完成的基线批次");
        AlertScoring.baseline(service.readJob(a, base).samples(), spec.metric());
        UUID id = UUID.randomUUID();
        var result =
                db
                        .query(
                                """
insert into cw_eval_alert_rule(id,project,client,actor,auth_until,baseline,metric,min_score,max_drop,quiet_minutes,inbox,state)
values(?,?,?,?,?,?,?,?,?,?,?,'ACTIVE') on conflict do nothing returning *
""",
                                AlertMonitoring::row,
                                id,
                                a.project(),
                                a.client(),
                                a.user(),
                                a.validUntil() == null ? null : Timestamp.from(a.validUntil()),
                                spec.baseline(),
                                spec.metric(),
                                spec.minScore(),
                                spec.maxDrop(),
                                spec.quietMinutes(),
                                spec.inbox())
                        .stream()
                        .findFirst()
                        .orElseThrow(() -> Fault.conflict("该基线和指标已有生效规则"));
        audit.record(a, "evaluation.alert.rule", id.toString());
        return result.rule();
    }

    private Rule lock(Actor a, UUID id) {
        service.check(a);
        var watch =
                db
                        .query(
                                """
select * from cw_eval_alert_rule where project=? and client=? and actor=? and id=? for update
""",
                                AlertMonitoring::row,
                                a.project(),
                                a.client(),
                                a.user(),
                                id)
                        .stream()
                        .findFirst()
                        .orElseThrow(Fault::missing);
        if (!watch.rule.state.equals("ACTIVE")) throw Fault.conflict("规则已停止或已阻断");
        return watch.rule;
    }

    @Transactional
    public void stop(Actor a, UUID id) {
        lock(a, id);
        db.update("update cw_eval_alert_rule set state='STOPPED' where id=?", id);
        audit.record(a, "evaluation.alert.stop", id.toString());
    }

    @Transactional(timeout = 15)
    public Scan scan(Actor a, UUID id, UUID job) {
        return inspect(a, lock(a, id), job);
    }

    private Scan inspect(Actor a, Rule rule, UUID job) {
        if (job == null) throw Fault.invalid("请选择完成批次");
        var spec = rule.spec();
        var base = store.job(a, spec.baseline(), false);
        var candidate = store.job(a, job, false);
        AlertScoring.comparable(base, candidate);
        if (job.equals(base.id())
                || candidate.finishedAt().isBefore(base.finishedAt())
                || !base.suiteId().equals(candidate.suiteId()))
            throw Fault.conflict("需同题集版本且完成时间不早于基线");
        if (db.update(
                        "insert into cw_eval_alert_seen(rule_id,job_id) values(?,?) on conflict do"
                            + " nothing",
                        rule.id,
                        job)
                == 0) {
            return new Scan(
                    db
                            .query(
                                    "select id from cw_eval_alert where rule_id=? and job_id=?",
                                    (r, n) -> r.getObject(1, UUID.class),
                                    rule.id,
                                    job)
                            .stream()
                            .findFirst()
                            .orElse(null),
                    true);
        }
        var initial = AlertScoring.baseline(service.readJob(a, base).samples(), spec.metric());
        var actual = AlertScoring.scores(service.readJob(a, candidate).samples(), spec.metric());
        var score = AlertScoring.compare(spec, initial, actual, quality.perQuestion(a.project(), rule.id()));
        if (score.failed().isEmpty()) return new Scan(null, false);
        UUID alert = UUID.randomUUID();
        boolean notice =
                Boolean.TRUE.equals(
                        db.queryForObject(
                                """
insert into cw_eval_alert(id,rule_id,job_id,baseline_score,score,reasons,failed,notice,state)
select ?,id,?,?,?,string_to_array(?,','),string_to_array(?,','),
    inbox and (quiet_until is null or quiet_until<=clock_timestamp()),'OPEN'
from cw_eval_alert_rule where id=? returning notice
""",
                                Boolean.class,
                                alert,
                                job,
                                score.baseline(),
                                score.current(),
                                String.join(",", score.reasons()),
                                String.join(",", score.failed()),
                                rule.id));
        if (notice)
            db.update(
                    """
update cw_eval_alert_rule set quiet_until=clock_timestamp()+interval '1 minute'*quiet_minutes where id=?
""",
                    rule.id);
        log(a, alert, "OPEN", null);
        return new Scan(alert, false);
    }

    void log(Actor a, UUID alert, String action, UUID verification) {
        db.update(
                "insert into cw_eval_alert_action(alert_id,action,actor,client,job_id)"
                    + " values(?,?,?,?,?)",
                alert,
                action,
                a.user(),
                a.client(),
                verification);
        audit.record(a, "evaluation.alert." + action.toLowerCase(Locale.ROOT), alert.toString());
    }

    Optional<Watch> next() {
        return db
                .query(
                        """
select * from cw_eval_alert_rule where state='ACTIVE' and due<=clock_timestamp()
order by due,id limit 1 for update skip locked
""",
                        AlertMonitoring::row)
                .stream()
                .findFirst();
    }

    // The SQL limits candidate selection; inspect repeats ownership and semantic checks in Java.
    void advance(Watch w, Actor actor) {
        service.check(actor);
        if (!w.owner.owns(actor)) throw Fault.forbidden();
        var id = w.rule.id;
        var next =
                db.query(
                        """
select j.id from cw_eval_job b join cw_eval_job j on j.suite_id=b.suite_id
where b.id=? and j.id<>b.id and j.status='COMPLETED' and j.finished_at>=b.finished_at
  and j.project=? and j.client=? and j.actor=? and j.mode=b.mode
  and j.agent_key is not distinct from b.agent_key
  and j.judge_release_id is not distinct from b.judge_release_id
  and j.request#>>'{external,adapter}' is not distinct from b.request#>>'{external,adapter}'
  and j.request#>>'{external,alias}' is not distinct from b.request#>>'{external,alias}'
  and not exists(select 1 from cw_eval_alert_seen s where s.rule_id=? and s.job_id=j.id)
order by j.finished_at,j.id limit 1
""",
                        (r, n) -> r.getObject(1, UUID.class),
                        w.rule.spec.baseline(),
                        actor.project(),
                        actor.client(),
                        actor.user(),
                        id);
        if (!next.isEmpty()) inspect(actor, w.rule, next.getFirst());
        db.update(
                "update cw_eval_alert_rule set attempts=0,due=clock_timestamp()+interval '1"
                    + " second'*? where id=?",
                next.isEmpty() ? 5 : 0,
                id);
    }

    void retry(Watch watch, boolean permanent) {
        db.update(
                """
                update cw_eval_alert_rule set attempts=attempts+1,
                state=case when attempts>=2 or ? then 'BLOCKED' else 'ACTIVE' end,
                due=clock_timestamp()+interval '10 seconds'*(attempts+1)
                where id=? and due=? and state='ACTIVE'
                """,
                permanent,
                watch.rule.id,
                Timestamp.from(watch.due));
    }
}
