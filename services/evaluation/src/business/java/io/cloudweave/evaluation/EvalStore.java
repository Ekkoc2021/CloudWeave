package io.cloudweave.evaluation;

import io.cloudweave.common.*;
import io.cloudweave.evaluation.EvalInputs.*;
import io.cloudweave.evaluation.EvalModel.*;
import io.cloudweave.evaluation.EvalRecords.*;
import io.cloudweave.identity.Actor;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.*;
import java.time.Instant;
import java.util.*;

@Repository
class EvalStore {
    private static final String OWNED = " project=? and client=? and actor=? ";
    private static final String JOB =
            "select"
                + " id,title,suite_id,mode,agent_key,release_id,judge_key,judge_release_id,status,done,total,priority,created_at,finished_at,error,request->'external'"
                + " as capture from cw_eval_job where "
                    + OWNED;
    private static final String ACTIVE = " status in ('QUEUED','RUNNING') ";
    private final JdbcTemplate db;
    private final Json json;

    private final io.cloudweave.cluster.JobOutbox outbox;

    EvalStore(io.cloudweave.cluster.JobOutbox outbox,
            JdbcTemplate db, Json json) {
        this.db = db;
        this.outbox = outbox;
        this.json = json;
    }

    private Suite suite(ResultSet rs, int n) throws SQLException {
        return new Suite(
                rs.getObject("id", UUID.class),
                rs.getString("suite_key"),
                rs.getString("title"),
                rs.getInt("revision"),
                List.of(json.read(rs.getString("questions"), Question[].class)),
                json.read(rs.getString("policy"), Policy.class),
                rs.getTimestamp("created_at").toInstant());
    }

    private static Instant instant(ResultSet rs, String col) throws SQLException {
        var stamp = rs.getTimestamp(col);
        return stamp == null ? null : stamp.toInstant();
    }

    private Job job(ResultSet rs, int n) throws SQLException {
        String capture = rs.getString("capture");
        return new Job(
                rs.getObject("id", UUID.class),
                rs.getString("title"),
                rs.getObject("suite_id", UUID.class),
                rs.getString("mode"),
                rs.getString("agent_key"),
                rs.getObject("release_id", UUID.class),
                rs.getString("judge_key"),
                rs.getObject("judge_release_id", UUID.class),
                rs.getString("status"),
                rs.getInt("done"),
                rs.getInt("total"),
                rs.getInt("priority"),
                instant(rs, "created_at"),
                instant(rs, "finished_at"),
                rs.getString("error"),
                capture == null ? null : json.read(capture, ExternalCapture.class));
    }

    List<Suite> suites(Actor a, int offset) {
        return db.query(
                "select * from cw_eval_suite where "
                        + OWNED
                        + " order by created_at desc,id limit 50 offset ?",
                this::suite,
                a.project(),
                a.client(),
                a.user(),
                offset);
    }

    Suite suite(Actor a, UUID id) {
        return db
                .query(
                        "select * from cw_eval_suite where " + OWNED + " and id=?",
                        this::suite,
                        a.project(),
                        a.client(),
                        a.user(),
                        id)
                .stream()
                .findFirst()
                .orElseThrow(Fault::missing);
    }

    Suite insert(Actor a, Draft draft) {
        RegressionRules.lock(db, a);
        // Serialize a new suite revision with the short final release check on its predecessor.
        // The unique index and revision condition below remain authoritative for writers.
        if (draft.expectedRevision() > 0)
            db.queryForList(
                    "select id from cw_eval_suite where project=? and client=? and actor=?"
                            + " and suite_key=? and revision=? for update",
                    UUID.class, a.project(), a.client(), a.user(), draft.key(), draft.expectedRevision());
        return db
                .query(
                        """
insert into cw_eval_suite(id,project,client,actor,suite_key,title,revision,questions,policy)
select ?,?,?,?,?,?,?+1,?::jsonb,?::jsonb
where ?=(select coalesce(max(revision),0) from cw_eval_suite
  where project=? and client=? and actor=? and suite_key=?)
on conflict do nothing returning *
""",
                        this::suite,
                        UUID.randomUUID(),
                        a.project(),
                        a.client(),
                        a.user(),
                        draft.key(),
                        draft.name(),
                        draft.expectedRevision(),
                        json.write(draft.questions()),
                        json.write(draft.policy()),
                        draft.expectedRevision(),
                        a.project(),
                        a.client(),
                        a.user(),
                        draft.key())
                .stream()
                .findFirst()
                .orElseThrow(() -> Fault.conflict("题集版本已变化，请重新读取"));
    }

    List<Job> jobs(Actor a, int offset) {
        return db.query(
                JOB + " order by created_at desc,id limit 100 offset ?",
                this::job,
                a.project(),
                a.client(),
                a.user(),
                offset);
    }

    Job job(Actor a, UUID id, boolean lock) {
        return db
                .query(
                        JOB + " and id=?" + (lock ? " for update" : ""),
                        this::job,
                        a.project(),
                        a.client(),
                        a.user(),
                        id)
                .stream()
                .findFirst()
                .orElseThrow(Fault::missing);
    }

    // Serializes only the short project admission transaction, never evaluation or inference.
    Optional<Job> previous(Actor a, String key, Launch request) {
        db.queryForList(
                "select pg_advisory_xact_lock(hashtextextended('cw.eval.' || ?,0))", a.project());
        return db
                .query(
                        "select *,request->'external' as capture,request=?::jsonb as same from"
                            + " cw_eval_job where "
                                + OWNED
                                + " and idem=?",
                        (rs, n) -> {
                            if (!rs.getBoolean("same")) throw Fault.conflict("幂等键不可用于不同的评测请求");
                            return job(rs, n);
                        },
                        json.write(request),
                        a.project(),
                        a.client(),
                        a.user(),
                        key)
                .stream()
                .findFirst();
    }

    Job submit(
            Actor a, String key, Launch request, int total, UUID release, UUID judge, int limit) {
        var count =
                db.queryForObject(
                        "select count(*) from cw_eval_job where project=? and " + ACTIVE,
                        Long.class,
                        a.project());
        if (count >= limit) throw new Fault(429, "EVAL_LIMIT", "项目评测任务已满");
        UUID id = UUID.randomUUID();
        db.update(
                """
insert into cw_eval_job(id,project,client,actor,auth_until,idem,request,suite_id,title,mode,
     agent_key,release_id,judge_key,judge_release_id,total,priority)
values(?,?,?,?,?,?,?::jsonb,?,?,?,?,?,?,?,?,?)
""",
                id,
                a.project(),
                a.client(),
                a.user(),
                a.validUntil() == null ? null : Timestamp.from(a.validUntil()),
                key,
                json.write(request),
                request.suiteId(),
                request.name(),
                request.replay() ? "REPLAY" : "LIVE",
                request.agentKey(),
                release,
                request.judgeKey(),
                judge,
                total,
                request.priority());
        outbox.append(id, io.cloudweave.cluster.JobSignal.Kind.EVAL);
        return job(a, id, false);
    }

    Optional<Work> claim() {
        // Aging avoids starvation when higher-priority work continues to arrive.
        return db
                .query(
                        """
select id,title,suite_id,mode,agent_key,release_id,judge_key,judge_release_id,status,done,total,
       priority,created_at,finished_at,error,project,client,actor,auth_until,target_run,judge_run,generation,spent,null::jsonb as capture
  from cw_eval_job where status in ('QUEUED','RUNNING') and next_at<=statement_timestamp()
  order by least(9,priority+floor(extract(epoch from statement_timestamp()-created_at)/30)) desc,
           next_at,id limit 1 for update skip locked
""",
                        this::work)
                .stream()
                .findFirst();
    }

    private Work work(ResultSet rs, int n) throws SQLException {
        return new Work(
                job(rs, n),
                rs.getString("project"),
                rs.getString("client"),
                rs.getString("actor"),
                instant(rs, "auth_until"),
                rs.getObject("target_run", UUID.class),
                rs.getObject("judge_run", UUID.class),
                rs.getLong("generation"),
                rs.getLong("spent"));
    }

    Cursor cursor(UUID id) {
        return db.queryForObject(
                "select generation from cw_eval_job where id=?",
                (rs, n) -> new Cursor(id, rs.getLong(1)),
                id);
    }

    List<Trace> replay(Job job, int start, int end) {
        // Expand the immutable payload once per batch rather than pulling the whole JSON per row.
        return db.query(
                """
                select item from cw_eval_job j cross join lateral
                 jsonb_array_elements(j.request->'traces') with ordinality as t(item,ord)
                where j.id=? and t.ord>? and t.ord<=? order by t.ord
                """,
                (rs, n) -> json.read(rs.getString(1), Trace.class),
                job.id(),
                start,
                end);
    }

    void saveReplay(Job job, List<Sample> samples) {
        int written =
                db.update(
                        """
                        insert into cw_eval_sample(job_id,position,question_id,payload)
                          select ?::uuid,? + ord::int-1,item->'trace'->>'id',item
                          from jsonb_array_elements(?::jsonb) with ordinality as t(item,ord)
                        """,
                        job.id(),
                        job.done(),
                        json.write(samples));
        if (written != samples.size()) throw Fault.conflict("评分批次写入不完整");
    }

    void waitFor(UUID id, UUID run, UUID judge) {
        db.update(
                """
update cw_eval_job set target_run=?,judge_run=?,next_at=clock_timestamp()+interval '180 milliseconds',
 generation=generation+1,status='RUNNING' where id=?
""",
                run,
                judge,
                id);
    }

    void save(Work w, int position, Sample sample) {
        db.update(
                """
                insert into cw_eval_sample(job_id,position,question_id,payload,target_run,judge_run)
                values(?,?,?,?::jsonb,?,?)
                """,
                w.job().id(),
                position,
                sample.trace().id(),
                json.write(sample),
                w.target(),
                w.judge());
    }

    void advance(UUID id, int done, long spent) {
        db.update(
                """
update cw_eval_job set target_run=null,judge_run=null,done=?,spent=?,generation=generation+1,
   status=case when total=? then 'COMPLETED' else 'RUNNING' end,
   finished_at=case when total=? then clock_timestamp() end,next_at=clock_timestamp()
where id=?
""",
                done,
                spent,
                done,
                done,
                id);
    }

    Optional<Work> unfinished(Cursor cursor) {
        return db
                .query(
                        "select *,null::jsonb as capture from cw_eval_job where id=? and"
                            + " generation=? and "
                                + ACTIVE
                                + " for update",
                        this::work,
                        cursor.id(),
                        cursor.generation())
                .stream()
                .findFirst();
    }

    void finish(UUID id, String state, String reason) {
        db.update(
                "update cw_eval_job set"
                        + " status=?,error=?,finished_at=clock_timestamp(),generation=generation+1"
                        + " where id=? and "
                        + ACTIVE,
                state,
                reason,
                id);
    }

    List<Sample> samples(UUID jobId) {
        return db.query(
                "select payload from cw_eval_sample where job_id=? order by position",
                (rs, n) -> json.read(rs.getString(1), Sample.class),
                jobId);
    }

    List<Review> reviews(UUID jobId) {
        return db.query(
                "select * from cw_eval_review where job_id=? order by created_at desc",
                (rs, n) ->
                        new Review(
                                rs.getObject("baseline", UUID.class),
                                rs.getString("decision"),
                                rs.getString("note"),
                                instant(rs, "created_at")),
                jobId);
    }

    Review review(UUID id, Decision d) {
        return db
                .query(
                        """
                        insert into cw_eval_review(job_id,baseline,decision,note) values(?,?,?,?)
                          on conflict do nothing returning created_at
                        """,
                        (rs, n) ->
                                new Review(
                                        d.baseline(),
                                        d.decision(),
                                        d.note(),
                                        rs.getTimestamp(1).toInstant()),
                        id,
                        d.baseline(),
                        d.decision(),
                        d.note())
                .stream()
                .findFirst()
                .orElseThrow(() -> Fault.conflict("这组评测已评审，请用新批次复测"));
    }
}
