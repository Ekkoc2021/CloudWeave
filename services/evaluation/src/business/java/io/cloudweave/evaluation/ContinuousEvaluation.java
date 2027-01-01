package io.cloudweave.evaluation;

import io.cloudweave.catalog.*;
import io.cloudweave.common.*;
import io.cloudweave.evaluation.EvalRecords.*;
import io.cloudweave.identity.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.*;
import java.time.Instant;
import java.util.*;

/** An approval binds one immutable baseline, cadence and budget. No raw business traffic. */
@Service
class ContinuousEvaluation {
    enum Risk {
        STANDARD,
        HIGH
    }

    record Spec(
            UUID baseline,
            Risk risk,
            int intervalSeconds,
            int slots,
            int samplePercent,
            long tokenBudget) {
        void validate(int minimum) {
            if (baseline == null
                    || risk == null
                    || intervalSeconds < minimum
                    || intervalSeconds > 604800
                    || slots < 1
                    || slots > 96
                    || samplePercent < 1
                    || samplePercent > 100
                    || risk == Risk.HIGH && samplePercent != 100
                    || tokenBudget < 1
                    || tokenBudget > 1_000_000_000)
                throw Fault.invalid("检查基线、风险、间隔、时段数、采样与 Token 预算。高风险要求全量");
        }

        // Deterministic ceiling allocation, first slot included, with no catch-up burst.
        boolean selects(int completed) {
            return (completed * samplePercent + 99) / 100
                    < ((completed + 1) * samplePercent + 99) / 100;
        }
    }

    private static final String READ =
            """
            select p.*, j.agent_key,j.release_id,j.judge_key,j.judge_release_id,j.suite_id,j.total
              from cw_eval_plan p join cw_eval_job j on p.baseline=j.id and p.project=j.project
            """;

    record Target(
            String agentKey,
            UUID releaseId,
            String judgeKey,
            UUID judgeReleaseId,
            UUID suiteId,
            int cases) {}

    record Entry(
            UUID id,
            Spec spec,
            Target target,
            String owner,
            String reviewer,
            String state,
            int slot,
            int launched,
            long tokens,
            long reserved,
            UUID lastJob,
            boolean running,
            String notice,
            Instant due,
            boolean mine,
            boolean canApprove) {}

    record Page(boolean enabled, int minimum, List<Entry> plans) {}

    record Grant(String project, String client, String user, Instant until) {
        Actor resolve(Identities identities) {
            return identities.resolve(project, client, user, until);
        }

        boolean owns(Actor a) {
            return project.equals(a.project())
                    && client.equals(a.client())
                    && user.equals(a.user());
        }
    }

    record Row(
            UUID id,
            Spec spec,
            Target target,
            Grant creator,
            Grant reviewer,
            String state,
            int slot,
            int launched,
            long tokens,
            long reserved,
            UUID lastJob,
            boolean running,
            String notice,
            Instant due) {
        Entry forActor(Actor a) {
            boolean mine = creator.owns(a);
            boolean mayApprove =
                    a.role() == MemberProfile.Role.OWNER
                            && !creator.user.equals(a.user())
                            && "PENDING".equals(state);
            return new Entry(
                    id,
                    spec,
                    target,
                    creator.user,
                    reviewer == null ? null : reviewer.user,
                    state,
                    slot,
                    launched,
                    tokens,
                    reserved,
                    lastJob,
                    running,
                    notice,
                    due,
                    mine,
                    mayApprove);
        }
    }

    private final JdbcTemplate db;
    private final EvaluationService service;
    private final Json json;
    private final Audit audit;
    private final CatalogPort catalog;
    private final boolean enabled;
    private final int minimum;

    ContinuousEvaluation(
            JdbcTemplate db,
            EvaluationService service,
            Json json,
            Audit audit,
            CatalogPort catalog,
            @Value("${cw.evaluation.plans-enabled:false}") boolean enabled,
            @Value("${cw.evaluation.enabled:true}") boolean workerEnabled,
            @Value("${cw.evaluation.live-enabled:true}") boolean liveEnabled,
            @Value("${cw.evaluation.plans-min-seconds:300}") int minimum) {
        this.db = db;
        this.service = service;
        this.json = json;
        this.audit = audit;
        this.catalog = catalog;
        this.enabled = enabled && workerEnabled && liveEnabled;
        this.minimum = minimum;
        if (minimum < 1 || minimum > 604800) throw new IllegalArgumentException("计划最小间隔超出范围");
    }

    boolean enabled() {
        return enabled;
    }

    void validate(Spec s) {
        s.validate(minimum);
    }

    private static Instant instant(ResultSet r, String field) throws SQLException {
        var v = r.getTimestamp(field);
        return v == null ? null : v.toInstant();
    }

    private Row map(ResultSet r, int n) throws SQLException {
        var project = r.getString("project");
        var owner =
                new Grant(
                        project,
                        r.getString("client"),
                        r.getString("actor"),
                        instant(r, "auth_until"));
        var reviewer =
                r.getString("reviewer") == null
                        ? null
                        : new Grant(
                                project,
                                r.getString("reviewer_client"),
                                r.getString("reviewer"),
                                instant(r, "reviewer_until"));
        return new Row(
                r.getObject("id", UUID.class),
                json.read(r.getString("spec"), Spec.class),
                new Target(
                        r.getString("agent_key"),
                        r.getObject("release_id", UUID.class),
                        r.getString("judge_key"),
                        r.getObject("judge_release_id", UUID.class),
                        r.getObject("suite_id", UUID.class),
                        r.getInt("total")),
                owner,
                reviewer,
                r.getString("state"),
                r.getInt("slot"),
                r.getInt("launched"),
                r.getLong("tokens"),
                r.getLong("reserved"),
                r.getObject("last_job", UUID.class),
                r.getBoolean("running"),
                r.getString("notice"),
                instant(r, "due"));
    }

    Row snapshot(UUID id, String project) {
        return lookup(id, project, false);
    }

    private Row lock(UUID id, String project) {
        return lookup(id, project, true);
    }

    private Row lookup(UUID id, String project, boolean lock) {
        return db
                .query(
                        READ + " where p.project=? and p.id=?" + (lock ? " for update of p" : ""),
                        this::map,
                        project,
                        id)
                .stream()
                .findFirst()
                .orElseThrow(Fault::missing);
    }

    Optional<Row> next() {
        return db
                .query(
                        READ
                                + """
where p.state='ACTIVE' and due<=statement_timestamp()
order by p.due,p.id limit 1 for update of p skip locked
""",
                        this::map)
                .stream()
                .findFirst();
    }

    Page list(Actor a, int offset) {
        service.check(a);
        if (offset < 0) throw Fault.invalid("无效页码");
        boolean all = a.role() == MemberProfile.Role.OWNER;
        var plans =
                db.query(
                        READ
                                + """
where p.project=? and (? or (p.actor=? and p.client=?))
                        order by p.created_at desc,p.id limit 50 offset ?
""",
                        this::map,
                        a.project(),
                        all,
                        a.user(),
                        a.client(),
                        offset);
        return new Page(enabled, minimum, plans.stream().map(row -> row.forActor(a)).toList());
    }

    @Transactional
    public Entry create(Actor a, Spec spec) {
        service.check(a);
        if (!enabled) throw Fault.forbidden();
        spec.validate(minimum);
        Detail detail = service.detail(a, spec.baseline);
        if (!detail.job().live() || !detail.job().complete() || !detail.report().passed())
            throw Fault.conflict("请选择本人门禁通过的在线基线");
        var target = detail.job();
        var config = catalog.version(a, target.agentKey(), target.releaseId()).spec();
        if (!Set.of(AgentSpec.Mode.CHAT, AgentSpec.Mode.RAG).contains(config.mode())
                || config.studio() != null
                || config.memoryRef() != null
                || config.tools() != null && !config.tools().isEmpty())
            throw Fault.invalid("计划仅支持无工作台扩展、工具与长期记忆的 CHAT 或 RAG");
        long estimate = detail.report().tokens();
        if (estimate < 1 || estimate > spec.tokenBudget) throw Fault.invalid("基线用量缺失或预算不足一批");
        UUID id = UUID.randomUUID();
        int n =
                db.update(
                        """
insert into cw_eval_plan(id,project,client,actor,auth_until,baseline,spec,state,reserved)
values(?,?,?,?,?,?,?::jsonb,'PENDING',?) on conflict do nothing
""",
                        id,
                        a.project(),
                        a.client(),
                        a.user(),
                        timestamp(a.validUntil()),
                        spec.baseline,
                        json.write(spec),
                        estimate);
        if (n != 1) throw Fault.conflict("该基线已有开放计划");
        audit.record(a, "evaluation.plan.create", id.toString());
        return lock(id, a.project()).forActor(a);
    }

    static Timestamp timestamp(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    @Transactional
    public Entry decide(Actor a, UUID id, boolean approve) {
        service.check(a);
        var row = lock(id, a.project());
        if (approve) {
            a.own();
            if (!enabled || a.user().equals(row.creator.user())) throw Fault.forbidden();
            if (!"PENDING".equals(row.state)) throw Fault.conflict("仅待审计划可通过");
            row.spec.validate(minimum);
            db.update(
                    """
update cw_eval_plan set state='ACTIVE',reviewer=?,reviewer_client=?,reviewer_until=?,due=clock_timestamp()
where id=?
""",
                    a.user(),
                    a.client(),
                    timestamp(a.validUntil()),
                    id);
        } else {
            if (!row.creator.owns(a)) a.own();
            if (!Set.of("ACTIVE", "PENDING").contains(row.state)) throw Fault.conflict("计划已经停止");
            db.update(
                    "update cw_eval_plan set"
                        + " state='STOPPED',due=null,notice='MANUAL_STOP',running=false where id=?",
                    id);
        }
        audit.record(
                a, approve ? "evaluation.plan.approve" : "evaluation.plan.stop", id.toString());
        return lock(id, a.project()).forActor(a);
    }
}
