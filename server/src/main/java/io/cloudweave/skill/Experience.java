package io.cloudweave.skill;

import io.cloudweave.catalog.*;
import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.registry.Registry;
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
            String publishedRef) {}

    public enum Action {
        APPROVE,
        REJECT,
        PUBLISH
    }

    private final JdbcTemplate db;
    private final Catalog catalog;
    private final Identities identities;
    private final Registry registry;
    private final ToolCatalog tools;
    private final Json json;
    private final Audit audit;

    public Experience(
            JdbcTemplate db,
            Catalog catalog,
            Identities identities,
            Registry registry,
            ToolCatalog tools,
            Audit audit,
            Json json) {
        this.json = json;
        this.db = db;
        this.catalog = catalog;
        this.identities = identities;
        this.registry = registry;
        this.tools = tools;
        this.audit = audit;
    }

    List<Candidate> list(Actor a, String key) {
        a.manage();
        identities.fresh(a);
        var release = catalog.version(a, Json.key(key), null);
        var spec = release.spec();
        var plan = spec.studio() == null ? null : spec.studio().learning();
        if (plan == null) return List.of();
        return db.query(
                """
with recent as (
    select r.learning_path as path from cw_run r
    where r.project=? and r.agent_key=? and r.release_id=? and r.status='completed'
      and r.learning_path is not null and r.forgotten_at is null and r.memory_eligible is not false
      and r.finished_at>now()-interval '30 days'
      and (r.flow_id is null or exists(select from cw_flow f where f.id=r.flow_id
           and f.project=r.project and f.status='COMPLETED' and f.erased_at is null))
      and cw_live_sources(r.project,r.citations) and cw_live_sources(r.project,r.context_sources)
    order by r.finished_at desc,r.id limit 2000
), evidence as (
    select path,count(*) n from recent group by path
    having count(*)>=? and count(*)*cardinality(string_to_array(path,','))>=?
)
select e.path,e.n,coalesce(d.state,'PENDING'),d.published_ref from evidence e
left join cw_skill_review d on d.project=? and d.release_id=? and d.path=e.path
order by e.n desc,e.path limit 100
""",
                (rs, i) -> {
                    String path = rs.getString(1);
                    int n = rs.getInt(2);
                    var steps = List.of(path.split(","));
                    var profile = derive(key, steps);
                    profile.validate(key, spec);
                    return new Candidate(
                            release.id(),
                            path,
                            n,
                            n * steps.size(),
                            profile,
                            rs.getString(3),
                            rs.getString(4));
                },
                a.project(),
                key,
                release.id(),
                plan.minRuns(),
                plan.minCalls(),
                a.project(),
                release.id());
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
    public Candidate decide(
            Actor a, String key, UUID release, String path, Action action, String skillKey) {
        a.own();
        if (db.queryForList(
                        "select active_id from cw_agent where project=? and agent_key=? and"
                                + " active_id=? for share",
                        UUID.class,
                        a.project(),
                        Json.key(key),
                        release)
                .isEmpty()) throw Fault.conflict("应用版本已变化");
        var row =
                list(a, key).stream()
                        .filter(c -> c.path().equals(path) && c.release().equals(release))
                        .findFirst()
                        .orElseThrow(() -> Fault.conflict("样本已失效或未过质量门槛"));
        if (action == Action.PUBLISH) {
            if (!"APPROVED".equals(row.state())) throw Fault.conflict("候选未获批准或已发布");
            if (skillKey == null || !tools.allowed(a).containsAll(row.skill().tools()))
                throw Fault.invalid("请填写新技能标识并确认工具仍开放");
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
update cw_skill_review set state='PUBLISHED',published_ref=?
where project=? and release_id=? and path=? and state='APPROVED' and reviewed_skill=?::jsonb
""",
                            saved.ref(),
                            a.project(),
                            release,
                            path,
                            json.write(row.skill()))
                    != 1) throw Fault.conflict("候选状态已变化");
        } else {
            String state = action == Action.APPROVE ? "APPROVED" : "REJECTED";
            if (db.update(
                            """
insert into cw_skill_review(project,release_id,path,state,reviewer,samples,reviewed_skill)
values(?,?,?,?,?,?,?::jsonb) on conflict do nothing
""",
                            a.project(),
                            release,
                            path,
                            state,
                            a.user(),
                            row.samples(),
                            json.write(row.skill()))
                    != 1) throw Fault.conflict("候选已处理");
        }
        audit.record(
                a,
                "skill." + action.name().toLowerCase(Locale.ROOT),
                release
                        + "/"
                        + UUID.nameUUIDFromBytes(
                                path.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        return list(a, key).stream()
                .filter(c -> c.path().equals(path))
                .findFirst()
                .orElseThrow(() -> Fault.conflict("候选已失效"));
    }
}
