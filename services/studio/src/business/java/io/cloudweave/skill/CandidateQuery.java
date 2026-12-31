package io.cloudweave.skill;

import io.cloudweave.catalog.*;
import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.skill.SkillQuality.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.*;
import java.util.*;

/**
 * Recompute eligibility from live sources. Never expose training run IDs, questions or reviewer
 * identities in the list.
 */
@Component
record CandidateQuery(JdbcTemplate db, Catalog catalog, Identities identities, Json json) {
    record Evidence(
            Experience.Candidate row,
            StudioSpec.Learning plan,
            String evaluator,
            List<String> contributors,
            String sources) {}

    private static final String SQL =
            """
with recent as (
    select r.learning_path as path,r.id,r.actor from cw_run r
    where r.project=? and r.agent_key=? and r.release_id=? and r.status='completed'
      and r.learning_path is not null and r.forgotten_at is null and r.memory_eligible is not false
      and r.finished_at>now()-interval '30 days'
      and not exists(select from cw_skill_feedback b where b.run_id=r.id and b.state='CONFIRMED')
      and (r.flow_id is null or exists(select from cw_flow f where f.id=r.flow_id
           and f.project=r.project and f.status='COMPLETED' and f.erased_at is null))
      and cw_live_sources(r.project,r.citations) and cw_live_sources(r.project,r.context_sources)
    order by r.finished_at desc,r.id limit 2000
), evidence as (
    select path,count(*) n,jsonb_agg(id) sources,jsonb_agg(distinct actor) authors from recent group by path
    having count(*)>=? and count(*)*cardinality(string_to_array(path,','))>=?
    order by n desc,path limit 100
)
select e.*,d.state,d.published_ref,t.id exam,t.evaluator,t.snapshot,t.run_id,t.labels,
    e.sources @> t.sources and not jsonb_exists(e.authors,t.evaluator) as valid_sources,r.status,r.answer,r.forgotten_at,
    v.approvals,v.veto,b.unresolved,h.enabled as live
from evidence e
left join cw_skill_review d on d.project=? and d.release_id=? and d.path=e.path
left join cw_resource h on h.project=d.project and h.kind='SKILL' and h.resource_key=split_part(d.published_ref,'@',1)
left join cw_skill_exam t on t.project=? and t.release_id=? and t.path=e.path and t.current_exam
left join cw_run r on r.id=t.run_id and r.project=t.project
cross join lateral (select count(*) filter(where approve) approvals,bool_or(not approve) veto
    from cw_skill_vote where exam=t.id) v
cross join lateral (select count(*) unresolved from cw_skill_feedback
    where project=? and release_id=? and path=e.path and state='OPEN') b
order by e.n desc,e.path
""";

    record Detail(String question, boolean apply, String predicted) {}

    // Only the management-authored shared test set is reviewable. Never read a business prompt.
    List<Detail> details(Actor a, String key, UUID exam) {
        a.manage();
        identities.fresh(a);
        var release = catalog.version(a, Json.key(key), null);
        var rows =
                db.query(
                        """
select q.question,t.labels->>(q.ord::int-1),r.answer::jsonb->>(q.ord::int-1)
from cw_skill_exam t join cw_run r on t.run_id=r.id and t.project=r.project and t.release_id=r.release_id
cross join lateral jsonb_array_elements_text((r.request->>'message')::jsonb->'questions')
    with ordinality q(question,ord)
where t.id=? and t.current_exam and t.project=? and t.release_id=? and r.assessment
    and r.status='completed' and r.forgotten_at is null order by q.ord
""",
                        (rs, n) -> new Detail(rs.getString(1), rs.getBoolean(2), rs.getString(3)),
                        exam,
                        a.project(),
                        release.id());
        if (rows.isEmpty()) throw Fault.missing();
        return rows;
    }

    List<Evidence> load(Actor a, String key) {
        a.manage();
        identities.fresh(a);
        var release = catalog.version(a, Json.key(key), null);
        var spec = release.spec();
        var plan = spec.studio() == null ? null : spec.studio().learning();
        if (plan == null) return List.of();
        String p = a.project();
        UUID id = release.id();
        return db.query(
                SQL,
                (rs, i) -> read(rs, key, id, spec, plan),
                p,
                key,
                id,
                plan.minRuns(),
                plan.minCalls(),
                p,
                id,
                p,
                id,
                p,
                id);
    }

    private Evidence read(
            ResultSet rs, String key, UUID release, AgentSpec spec, StudioSpec.Learning plan)
            throws SQLException {
        String path = rs.getString("path");
        int n = rs.getInt("n");
        var steps = List.of(path.split(","));
        var profile = Experience.derive(key, steps);
        profile.validate(key, spec);
        int approvals = rs.getInt("approvals"), open = rs.getInt("unresolved");
        UUID exam = rs.getObject("exam", UUID.class);
        Score score = null;
        String state = "PENDING";
        if (rs.getString("published_ref") != null)
            state = rs.getBoolean("live") ? "PUBLISHED" : "SUSPENDED";
        else if ("REJECTED".equals(rs.getString("state")) || rs.getBoolean("veto"))
            state = "REJECTED";
        else if (open > 0) state = "PAUSED";
        else if (exam != null) {
            if (!rs.getBoolean("valid_sources")
                    || rs.getTimestamp("forgotten_at") != null
                    || !profile.equals(json.read(rs.getString("snapshot"), SkillProfile.class)))
                state = "STALE";
            else if ("completed".equals(rs.getString("status"))) {
                score =
                        SkillQuality.grade(
                                plan,
                                path,
                                json.read(rs.getString("labels"), Boolean[].class),
                                json.read(rs.getString("answer"), String[].class));
                state =
                        !score.passed()
                                ? "FAILED"
                                : approvals >= plan.reviewers() ? "APPROVED" : "REVIEW";
            } else
                state =
                        Set.of("queued", "running").contains(rs.getString("status"))
                                ? "EVALUATING"
                                : "FAILED";
        }
        var quality =
                new Result(
                        exam,
                        rs.getObject("run_id", UUID.class),
                        approvals,
                        plan.reviewers(),
                        open,
                        score);
        var row =
                new Experience.Candidate(
                        release,
                        path,
                        n,
                        n * steps.size(),
                        profile,
                        state,
                        rs.getString("published_ref"),
                        quality);
        return new Evidence(
                row,
                plan,
                rs.getString("evaluator"),
                List.of(json.read(rs.getString("authors"), String[].class)),
                rs.getString("sources"));
    }
}
