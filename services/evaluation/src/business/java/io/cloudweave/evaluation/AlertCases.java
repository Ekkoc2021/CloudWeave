package io.cloudweave.evaluation;

import io.cloudweave.common.*;
import io.cloudweave.evaluation.EvalRecords.*;
import io.cloudweave.identity.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.*;
import java.time.Instant;
import java.util.*;

@Service
class AlertCases {
    enum Verdict {
        ACCEPT,
        REWORK
    }

    record Version(Integer version) {}

    record Verify(Integer version, UUID job) {}

    record Review(Integer version, Verdict decision) {}

    record Action(String action, Instant at) {}

    /** Only numeric aggregates of the affected subset cross the reviewer boundary. */
    record Retest(
            boolean passed,
            int total,
            int measured,
            double coverage,
            Double minimum,
            Double mean,
            Instant at) {
        boolean complete(int affected, AlertScoring.Spec rule) {
            return passed
                    && total >= affected
                    && measured == affected
                    && coverage == 1d
                    && minimum != null
                    && !rule.low(minimum)
                    && !rule.unsafe(minimum);
        }
    }

    record Summary(
            UUID id,
            String metric,
            double minimum,
            double maxDrop,
            double baseline,
            Double current,
            List<String> reasons,
            int affected,
            String state,
            int version,
            Instant createdAt,
            boolean mine,
            boolean unread,
            boolean canReview,
            Retest retest,
            UUID job,
            UUID regression,
            UUID verified,
            List<String> failed) {}

    record Page(List<AlertMonitoring.Rule> rules, List<Summary> alerts, int unread) {}

    record Detail(Summary alert, List<Action> history) {}

    private record Case(Summary summary, AlertScoring.Spec spec) {}

    private static final String READ =
            """
select c.*,r.project,r.client,r.actor,r.baseline,r.metric,r.min_score,r.max_drop,r.quiet_minutes,r.inbox,
       evidence.*
from cw_eval_alert c join cw_eval_alert_rule r on r.id=c.rule_id
left join lateral (
    select j.total as retest_total, a.created_at as checked_at, a.action='VERIFIED' as passed,
           count(m.score) as measured, min(m.score) as lowest, avg(m.score) as average_score
    from cw_eval_job j join cw_eval_alert_action a on a.alert_id=c.id and a.job_id=j.id
    join cw_eval_sample s on s.job_id=j.id and s.question_id=any(c.failed)
    left join lateral (
        select (item->>'score')::double precision as score
        from jsonb_array_elements(s.payload->'metrics') item where item->>'key'=r.metric limit 1
    ) m on true
    where j.id=c.verified_id and j.suite_id=c.suite_id and j.status='COMPLETED'
      and j.project=r.project and j.actor=r.actor and j.client=r.client
    group by j.total, a.created_at, a.action
) evidence on true
where r.project=? and ((r.actor=? and r.client=?) or (? and r.actor<>?))
""";
    private final EvaluationService service;
    private final EvalStore store;
    private final AlertMonitoring monitor;
    private final JdbcTemplate db;

    AlertCases(
            EvaluationService service, EvalStore store, AlertMonitoring monitor, JdbcTemplate db) {
        this.service = service;
        this.store = store;
        this.monitor = monitor;
        this.db = db;
    }

    private Case map(ResultSet r, Actor a) throws SQLException {
        var spec = AlertMonitoring.spec(r);
        boolean mine =
                a.user().equals(r.getString("actor")) && a.client().equals(r.getString("client"));
        var failed = List.of((String[]) r.getArray("failed").getArray());
        String state = r.getString("state");
        Retest evidence = null;
        if (r.getTimestamp("checked_at") != null) {
            int measured = r.getInt("measured");
            evidence =
                    new Retest(
                            r.getBoolean("passed"),
                            r.getInt("retest_total"),
                            measured,
                            (double) measured / failed.size(),
                            r.getObject("lowest", Double.class),
                            r.getObject("average_score", Double.class),
                            r.getTimestamp("checked_at").toInstant());
        }
        return new Case(
                new Summary(
                        r.getObject("id", UUID.class),
                        spec.metric(),
                        spec.minScore(),
                        spec.maxDrop(),
                        r.getDouble("baseline_score"),
                        r.getObject("score", Double.class),
                        List.of((String[]) r.getArray("reasons").getArray()),
                        failed.size(),
                        state,
                        r.getInt("version"),
                        r.getTimestamp("created_at").toInstant(),
                        mine,
                        mine && r.getBoolean("notice") && !r.getBoolean("opened"),
                        !mine
                                && state.equals("VERIFIED")
                                && evidence != null
                                && evidence.complete(failed.size(), spec),
                        evidence,
                        mine ? r.getObject("job_id", UUID.class) : null,
                        mine ? r.getObject("suite_id", UUID.class) : null,
                        mine ? r.getObject("verified_id", UUID.class) : null,
                        mine ? failed : List.of()),
                spec);
    }

    Page list(Actor a, int offset) {
        service.check(a);
        if (offset < 0) throw Fault.invalid("页码无效");
        var rows =
                db.query(
                        READ + " order by c.created_at desc,c.id limit 50 offset ?",
                        (r, n) -> map(r, a).summary,
                        a.project(),
                        a.user(),
                        a.client(),
                        a.role() == MemberProfile.Role.OWNER,
                        a.user(),
                        offset);
        int count =
                db.queryForObject(
                        """
select count(*) from cw_eval_alert c join cw_eval_alert_rule r on r.id=c.rule_id
where r.project=? and r.actor=? and r.client=? and c.notice and not c.opened
""",
                        Integer.class,
                        a.project(),
                        a.user(),
                        a.client());
        return new Page(monitor.rules(a, offset), rows, count);
    }

    private Case find(Actor a, UUID id, boolean lock) {
        service.check(a);
        return db
                .query(
                        READ + " and c.id=?" + (lock ? " for update of c" : ""),
                        (r, n) -> map(r, a),
                        a.project(),
                        a.user(),
                        a.client(),
                        a.role() == MemberProfile.Role.OWNER,
                        a.user(),
                        id)
                .stream()
                .findFirst()
                .orElseThrow(Fault::missing);
    }

    @Transactional(
            readOnly = true,
            isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Detail detail(Actor a, UUID id) {
        var c = find(a, id, false);
        var events =
                db.query(
                        "select action,created_at from cw_eval_alert_action where alert_id=? order"
                                + " by seq",
                        (r, n) -> new Action(r.getString(1), r.getTimestamp(2).toInstant()),
                        id);
        return new Detail(c.summary, events);
    }

    private Case locked(Actor a, UUID id, Integer version, boolean mine) {
        var row = find(a, id, true);
        if (mine != row.summary.mine) throw Fault.forbidden();
        if (version == null || version < 1) throw Fault.invalid("需提供告警版本");
        if (version != row.summary.version) throw Fault.conflict("告警已更新，请刷新");
        return row;
    }

    @Transactional
    public Summary read(Actor a, UUID id, Version v) {
        var row = locked(a, id, v.version, true);
        if (row.summary.unread) {
            db.update("update cw_eval_alert set opened=true where id=?", id);
            monitor.log(a, id, "READ", null);
        }
        return find(a, id, false).summary;
    }

    @Transactional
    public Summary regression(Actor a, UUID id, Version v) {
        var c = locked(a, id, v.version, true).summary;
        if (!"OPEN".equals(c.state)) throw Fault.conflict("该告警已构建回归题集");
        var source = store.job(a, c.job, false);
        var original = service.readJob(a, source);
        var suite = store.suite(a, source.suiteId());
        var selected = suite.questions().stream().filter(q -> c.failed.contains(q.id())).toList();
        if (selected.size() != c.affected) throw Fault.conflict("失败样本与原题无法一一对应");
        // Optional requirements may depend on labels absent from the failed rows.
        // Keep all original questions if reducing them would risk losing evidence.
        if (needsCompanions(suite.policy(), original.samples(), c.failed))
            selected = suite.questions();
        var regression =
                service.save(
                        a,
                        new EvalInputs.Draft(
                                "reg-" + id,
                                "质量回归 " + id.toString().substring(0, 8),
                                0,
                                selected,
                                suite.policy()));
        db.update(
                "update cw_eval_alert set suite_id=?,state='REGRESSION',version=version+1 where"
                        + " id=?",
                regression.id(),
                id);
        monitor.log(a, id, "REGRESSION", null);
        return find(a, id, false).summary;
    }

    static boolean needsCompanions(
            EvalModel.Policy policy, List<EvalModel.Sample> samples, List<String> failed) {
        for (var key : policy.requiredMetrics()) {
            if (EvalInputs.BASE.contains(key)) continue;
            var scores = AlertScoring.scores(samples, key);
            if (failed.stream().anyMatch(id -> scores.get(id) == null)) return true;
        }
        return false;
    }

    @Transactional
    public Summary verify(Actor a, UUID id, Verify request) {
        var row = locked(a, id, request.version, true);
        var c = row.summary;
        if (request.job == null) throw Fault.invalid("缺少回归批次");
        if (!Set.of("REGRESSION", "REWORK", "FAILED").contains(c.state))
            throw Fault.conflict("当前状态不接受复测");
        var replay = store.job(a, request.job, false);
        if (!c.regression.equals(replay.suiteId())) throw Fault.conflict("需使用本告警生成的回归题集版本");
        var base = store.job(a, row.spec.baseline(), false);
        AlertScoring.comparable(base, replay);
        if (Boolean.TRUE.equals(
                db.queryForObject(
                        """
                        select exists(select 1 from cw_eval_alert_action where alert_id=? and
                          (job_id=? or (action='REWORK' and created_at>=?)))
                        """,
                        Boolean.class,
                        id,
                        request.job,
                        Timestamp.from(replay.createdAt()))))
            throw Fault.conflict("不得复用已核验或退回前的批次");
        var latest = service.readJob(a, replay);
        var before = AlertScoring.baseline(service.readJob(a, base).samples(), c.metric);
        var selected = AlertScoring.scores(latest.samples(), c.metric);
        selected.keySet().retainAll(c.failed);
        boolean pass =
                latest.report().passed()
                        && AlertScoring.recovered(row.spec, c.failed, before, selected);
        String state = pass ? "VERIFIED" : "FAILED";
        db.update(
                "update cw_eval_alert set verified_id=?,state=?,version=version+1 where id=?",
                request.job,
                state,
                id);
        monitor.log(a, id, state, request.job);
        return find(a, id, false).summary;
    }

    @Transactional
    public Summary review(Actor a, UUID id, Review request) {
        a.own();
        var row = locked(a, id, request.version, false);
        if (request.decision == null) throw Fault.invalid("请选择复核结论");
        if (!row.summary.canReview) throw Fault.conflict("只允许独立复核已通过回归的告警");
        String state = request.decision == Verdict.ACCEPT ? "CLOSED" : "REWORK";
        db.update("update cw_eval_alert set state=?,version=version+1 where id=?", state, id);
        monitor.log(a, id, state, null);
        return find(a, id, false).summary;
    }
}
