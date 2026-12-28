package io.cloudweave.skill;

import io.cloudweave.common.*;
import io.cloudweave.governance.ProjectRules;
import io.cloudweave.identity.*;
import io.cloudweave.registry.Registry;
import io.cloudweave.runtime.RunStore;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
public class SkillFeedback {
    enum Reason {
        UNSAFE,
        WRONG_RESULT,
        IRRELEVANT
    }

    enum Resolution {
        CONFIRMED,
        DISMISSED
    }

    record Issue(UUID run, UUID release, String path, String reason, String publishedRef) {}

    private final ProjectRules rules;
    private final JdbcTemplate db;
    private final RunStore runs;
    private final Audit audit;
    private final Identities identities;
    private final Registry registry;

    SkillFeedback(
            ProjectRules rules,
            JdbcTemplate db,
            RunStore runs,
            Audit audit,
            Identities identities,
            Registry registry) {
        this.rules = rules;
        this.db = db;
        this.runs = runs;
        this.audit = audit;
        this.identities = identities;
        this.registry = registry;
    }

    @Transactional
    public void report(Actor a, UUID id, Reason reason) {
        if (a.channel() == MemberProfile.Channel.DELEGATED) throw Fault.forbidden();
        rules.lock(a.project());
        identities.fresh(a);
        var run = runs.require(a, id);
        String path =
                db.queryForObject(
                        "select learning_path from cw_run where id=? for update", String.class, id);
        if (path == null || !"completed".equals(run.status())) throw Fault.conflict("该任务没有学习路径");
        if (db.update(
                        """
insert into cw_skill_feedback(run_id,project,agent_key,release_id,path,reporter,reason)
values(?,?,?,?,?,?,?) on conflict do nothing
""",
                        id,
                        a.project(),
                        run.agentKey(),
                        run.releaseId(),
                        path,
                        a.user(),
                        reason.name())
                != 1) throw Fault.conflict("该任务已提交反馈");
        // A complaint cannot be used to erase a veto or bypass the publication record.
        db.update(
                """
update cw_skill_exam t set current_exam=false where project=? and release_id=? and path=? and current_exam
and not exists(select from cw_skill_vote where exam=t.id and not approve)
and not exists(select from cw_skill_review where exam=t.id and state='PUBLISHED')
""",
                a.project(),
                run.releaseId(),
                path);
        audit.record(a, "skill.feedback", id.toString());
    }

    List<Issue> queue(Actor a, String key) {
        a.manage();
        identities.fresh(a);
        return db.query(
                """
select b.run_id,b.release_id,b.path,b.reason,d.published_ref
from cw_skill_feedback b left join cw_skill_review d using(project,release_id,path)
where b.project=? and b.agent_key=? and b.state='OPEN' order by b.created_at,b.run_id limit 100
""",
                (rs, n) ->
                        new Issue(
                                rs.getObject(1, UUID.class),
                                rs.getObject(2, UUID.class),
                                rs.getString(3),
                                rs.getString(4),
                                rs.getString(5)),
                a.project(),
                Json.key(key));
    }

    @Transactional
    public void resolve(Actor a, String key, UUID run, Resolution resolution) {
        a.manage();
        rules.lock(a.project());
        identities.fresh(a);
        if (db.update(
                        """
update cw_skill_feedback set state=?,moderator=?,resolved_at=clock_timestamp()
where project=? and agent_key=? and run_id=? and reporter<>? and state='OPEN'
""",
                        resolution.name(),
                        a.user(),
                        a.project(),
                        Json.key(key),
                        run,
                        a.user())
                != 1) throw Fault.conflict("仅其他管理成员可处置本项目待处理反馈");
        if (resolution == Resolution.CONFIRMED) {
            db.queryForList(
                            """
select d.published_ref from cw_skill_feedback b join cw_skill_review d using(project,release_id,path)
where b.run_id=? and d.state='PUBLISHED'
""",
                            String.class,
                            run)
                    .forEach(ref -> suspend(a, ref));
        }
        audit.record(a, "skill." + resolution.name().toLowerCase(Locale.ROOT), run.toString());
    }

    private void suspend(Actor a, String ref) {
        String key = ref.substring(0, ref.indexOf('@'));
        long rev = Long.parseLong(ref.substring(ref.indexOf('@') + 1));
        List<Long> live =
                db.queryForList(
                        "select revision from cw_resource where project=? and kind='SKILL' and"
                                + " resource_key=? and enabled for update",
                        Long.class,
                        a.project(),
                        key);
        if (live.isEmpty()) return;
        if (live.getFirst() != rev) throw Fault.conflict("技能已有新版，请先复核并停用当前版本");
        var profile = registry.resolve(a, Registry.Kind.SKILL, ref, SkillProfile.class);
        registry.save(
                a,
                Registry.Kind.SKILL,
                key,
                new Registry.Change<>(rev, false, profile),
                SkillProfile.class);
    }
}
