package io.cloudweave.skill;

import io.cloudweave.common.*;
import io.cloudweave.governance.ProjectRules;
import io.cloudweave.identity.*;
import io.cloudweave.registry.Registry;
import io.cloudweave.runtime.RunStore;
import io.cloudweave.tool.ToolCatalog;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * Candidates are derived from committed runs. No prompt, model answer, parameters or tool output is
 * copied.
 */
@Service
public class Experience {
    public record Candidate(
            UUID release,
            String path,
            int samples,
            int calls,
            SkillProfile skill,
            String state,
            String publishedRef,
            SkillQuality.Result quality) {}

    public enum Action {
        APPROVE,
        REJECT,
        PUBLISH
    }

    private final JdbcTemplate db;
    private final CandidateQuery query;
    private final RunStore runs;
    private final ProjectRules rules;
    private final Identities identities;
    private final Registry registry;
    private final ToolCatalog tools;
    private final Json json;
    private final Audit audit;

    public Experience(
            JdbcTemplate db,
            CandidateQuery query,
            RunStore runs,
            ProjectRules rules,
            Identities identities,
            Registry registry,
            ToolCatalog tools,
            Audit audit,
            Json json) {
        this.json = json;
        this.db = db;
        this.query = query;
        this.runs = runs;
        this.rules = rules;
        this.identities = identities;
        this.registry = registry;
        this.tools = tools;
        this.audit = audit;
    }

    List<Candidate> list(Actor a, String key) {
        return query.load(a, key).stream().map(CandidateQuery.Evidence::row).toList();
    }

    static SkillProfile derive(String agent, List<String> steps) {
        String descriptor = String.join(" → ", steps);
        var p =
                new SkillProfile(
                        "经验 · " + agent,
                        "已审核后可用的工具路径，共 " + steps.size() + " 步",
                        "先核对当前业务目标、对象授权与审批状态。仅在各步都适用时按顺序调用 "
                                + descriptor
                                + "。逐步核对返回值，缺少条件或调用失败时停止。涉及写操作仍须执行既定审批与补偿规则。",
                        SkillProfile.Loading.INLINE,
                        false,
                        List.of(agent),
                        steps);
        p.check();
        return p;
    }

    @Transactional
    public Candidate start(
            Actor a,
            String key,
            UUID release,
            String path,
            List<SkillQuality.Example> cases,
            UUID previous) {
        var evidence = lock(a, key, release, path);
        Candidate row = evidence.row();
        if (!Objects.equals(row.quality().exam(), previous)
                || !Set.of("PENDING", "FAILED", "STALE").contains(row.state()))
            throw Fault.conflict("当前候选不能发起评测");
        if (evidence.contributors().contains(a.user())) throw Fault.forbidden();
        SkillQuality.validate(cases, evidence.plan());
        var questions = cases.stream().map(SkillQuality.Example::question).toList();
        if (Boolean.TRUE.equals(
                db.queryForObject(
                        """
select exists(select from cw_run where project=? and release_id=? and learning_path is not null
and finished_at>now()-interval '30 days' and forgotten_at is null and
regexp_replace(lower(normalize(request->>'message',NFKC)),'[[:space:]]','','g')
in(select jsonb_array_elements_text(?::jsonb)))
""",
                        Boolean.class,
                        a.project(),
                        release,
                        json.write(questions.stream().map(SkillQuality::canonical).toList()))))
            throw Fault.invalid("评测题与近期学习样本重复");
        if (previous != null)
            db.update("update cw_skill_exam set current_exam=false where id=?", previous);
        UUID id = UUID.randomUUID();
        String prompt =
                json.write(
                        Map.of(
                                "questions",
                                questions,
                                "path",
                                path,
                                "instructions",
                                row.skill.instructions()));
        var run = runs.assess(a, key, release, id, prompt);
        db.update(
                """
insert into cw_skill_exam(id,project,release_id,path,evaluator,client,auth_until,run_id,labels,snapshot,sources)
values(?,?,?,?,?,?,?,?,?::jsonb,?::jsonb,?::jsonb)
""",
                id,
                a.project(),
                release,
                path,
                a.user(),
                a.client(),
                expiry(a),
                run.runId(),
                json.write(cases.stream().map(SkillQuality.Example::apply).toList()),
                json.write(row.skill()),
                evidence.sources());
        audit.record(a, "skill.assess", id.toString());
        return current(a, key, release, path).row();
    }

    private CandidateQuery.Evidence lock(Actor a, String key, UUID release, String path) {
        a.manage();
        rules.lock(a.project());
        if (db.queryForList(
                        "select active_id from cw_agent where project=? and agent_key=? and"
                                + " active_id=? for share",
                        UUID.class,
                        a.project(),
                        Json.key(key),
                        release)
                .isEmpty()) throw Fault.conflict("应用版本已变化");
        return current(a, key, release, path);
    }

    private CandidateQuery.Evidence current(Actor a, String key, UUID release, String path) {
        return query.load(a, key).stream()
                .filter(c -> c.row().path().equals(path) && c.row().release().equals(release))
                .findFirst()
                .orElseThrow(() -> Fault.conflict("样本已失效或未过质量门槛"));
    }

    private static java.sql.Timestamp expiry(Actor a) {
        return a.validUntil() == null ? null : java.sql.Timestamp.from(a.validUntil());
    }

    @Transactional
    public Candidate decide(
            Actor a,
            String key,
            UUID release,
            String path,
            Action action,
            String skillKey,
            UUID exam) {
        if (action == Action.PUBLISH) a.own();
        var evidence = lock(a, key, release, path);
        var row = evidence.row();
        if (exam == null
                || !exam.equals(row.quality.exam())
                || !Set.of("REVIEW", "APPROVED").contains(row.state()))
            throw Fault.conflict("请核对评测批次、得分和复核状态");
        if (a.user().equals(evidence.evaluator())) throw Fault.forbidden();
        if (action == Action.PUBLISH) {
            if (!"APPROVED".equals(row.state())) throw Fault.conflict("尚未通过复核");
            publish(a, evidence, skillKey);
        } else {
            if (evidence.contributors().contains(a.user())) throw Fault.forbidden();
            if (db.update(
                            """
insert into cw_skill_vote(exam,member,client,auth_until,approve) values(?,?,?,?,?) on conflict do nothing
""",
                            exam,
                            a.user(),
                            a.client(),
                            expiry(a),
                            action == Action.APPROVE)
                    != 1) throw Fault.conflict("本人已复核");
        }
        audit.record(a, "skill." + action.name().toLowerCase(Locale.ROOT), exam.toString());
        return current(a, key, release, path).row();
    }

    private void publish(Actor a, CandidateQuery.Evidence evidence, String skillKey) {
        var row = evidence.row();
        if (skillKey == null || !tools.allowed(a).containsAll(row.skill().tools()))
            throw Fault.invalid("请填写新技能标识并确认工具仍开放");
        UUID exam = row.quality.exam();
        var valid =
                db.query(
                        "select member,client,auth_until from cw_skill_vote where exam=? and"
                                + " approve",
                        (rs, n) -> {
                            String member = rs.getString(1);
                            if (member.equals(a.user())) throw Fault.forbidden();
                            if (evidence.contributors().contains(member)) return false;
                            var until = rs.getTimestamp(3);
                            try {
                                identities
                                        .resolve(
                                                a.project(),
                                                rs.getString(2),
                                                member,
                                                until == null ? null : until.toInstant())
                                        .manage();
                                return true;
                            } catch (Fault denied) {
                                if (denied.status == 403
                                        || denied.status == 404
                                        || denied.status == 401) return false;
                                throw denied;
                            }
                        },
                        exam);
        if (valid.stream().filter(Boolean::booleanValue).count() < row.quality.required())
            throw Fault.conflict("有效票数不足，需其他管理成员复核");
        identities.fresh(a);
        var saved =
                registry.save(
                        a,
                        Registry.Kind.SKILL,
                        Json.key(skillKey),
                        new Registry.Change<>(0L, true, row.skill()),
                        SkillProfile.class);
        if (db.update(
                        """
insert into cw_skill_review(project,release_id,path,state,reviewer,samples,reviewed_skill,published_ref,exam)
values(?,?,?,'PUBLISHED',?,?,?::jsonb,?,?) on conflict(project,release_id,path)
do update set state='PUBLISHED',reviewer=excluded.reviewer,samples=excluded.samples,
reviewed_skill=excluded.reviewed_skill,published_ref=excluded.published_ref,exam=excluded.exam,
reviewed_at=clock_timestamp() where cw_skill_review.state='APPROVED'
""",
                        a.project(),
                        row.release(),
                        row.path(),
                        a.user(),
                        row.samples(),
                        json.write(row.skill()),
                        saved.ref(),
                        exam)
                != 1) throw Fault.conflict("候选状态已变化");
    }
}
