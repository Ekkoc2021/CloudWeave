package io.cloudweave.evaluation;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalRecords.Suite;
import io.cloudweave.identity.Actor;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/** Rule and suite changes serialize with final publication in the control database. */
@Repository
class RegressionRules {
    private final JdbcTemplate db;

    RegressionRules(JdbcTemplate db) {
        this.db = db;
    }

    record Rule(
            long revision,
            boolean enabled,
            String client,
            String owner,
            UUID suite,
            String judge,
            int minutes,
            UUID job,
            UUID baseline) {
        static final Rule NONE = new Rule(0, false, null, null, null, null, 60, null, null);

        boolean owned(Actor actor) {
            return !enabled || client.equals(actor.client()) && owner.equals(actor.user());
        }
    }

    Rule current(Actor a, String key) {
        return db.query(
                        "select * from cw_agent_regression where project=? and agent_key=?",
                        (r, n) -> new Rule(
                                r.getLong("revision"),
                                r.getBoolean("enabled"),
                                r.getString("client"),
                                r.getString("actor"),
                                r.getObject("suite_id", UUID.class),
                                r.getString("judge_key"),
                                r.getInt("max_age_minutes"),
                                r.getObject("job_id", UUID.class),
                                r.getObject("baseline", UUID.class)),
                        a.project(), key)
                .stream().findFirst().orElse(Rule.NONE);
    }

    void save(Actor a, String key, Rule rule) {
        db.update(
                """
insert into cw_agent_regression(project,agent_key,revision,enabled,client,actor,suite_id,
                                judge_key,max_age_minutes)
values (?,?,?,?,?,?,?,?,?)
on conflict(project,agent_key) do update set revision=excluded.revision,enabled=excluded.enabled,
  client=excluded.client,actor=excluded.actor,suite_id=excluded.suite_id,judge_key=excluded.judge_key,
  max_age_minutes=excluded.max_age_minutes,job_id=null,baseline=null
""",
                a.project(), key, rule.revision(), rule.enabled(), a.client(), a.user(),
                rule.suite(), rule.judge(), rule.minutes());
    }

    void attach(Actor a, String key, Rule rule, UUID job, UUID baseline) {
        if (db.update(
                        """
update cw_agent_regression set job_id=?,baseline=?
where project=? and agent_key=? and revision=? and enabled and client=? and actor=?
""",
                        job, baseline, a.project(), key, rule.revision(), a.client(), a.user()) != 1)
            throw Fault.conflict("回归策略已变化，请刷新");
    }

    boolean latest(Actor a, Suite suite, boolean lock) {
        if (lock) {
            // Suite writers take FOR UPDATE on this same predecessor before inserting a successor.
            db.queryForList("select id from cw_eval_suite where id=? for share", UUID.class, suite.id());
        }
        return Boolean.TRUE.equals(db.queryForObject(
                """
select not exists(select from cw_eval_suite where project=? and client=? and actor=?
                  and suite_key=? and revision>?)
""",
                Boolean.class, a.project(), a.client(), a.user(), suite.key(), suite.revision()));
    }

    // The worker writes finished_at with the database clock. Never mix host clocks
    // when calculating an eligibility window across replicas.
    Instant now() {
        return db.queryForObject("select clock_timestamp()", Timestamp.class).toInstant();
    }

    // Studio holds the same transaction lock through activation. No table grants are shared.
    static void lock(JdbcTemplate db, Actor actor) {
        if (!Boolean.TRUE.equals(db.queryForObject(
                "select pg_try_advisory_xact_lock(hashtextextended('cw.regression.' || ?,0))",
                Boolean.class, actor.project())))
            throw Fault.conflict("正在变更回归配置或发布，请稍后重试");
    }

    // Serialize duplicate submissions before reading the rule. This separate key is never
    // acquired by Studio, so publication retains its fail-fast cross-service lock ordering.
    void submission(Actor actor, String key) {
        db.query("select pg_advisory_xact_lock(hashtextextended('cw.regression.submit.' || ?,0))",
                result -> {}, actor.project() + "/" + key);
    }

    void lock(Actor actor) {
        lock(db, actor);
    }
}
