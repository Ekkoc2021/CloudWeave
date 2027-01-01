package io.cloudweave.skill;

import io.cloudweave.catalog.*;
import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.runtime.LearningRuns;
import io.cloudweave.runtime.LearningRuns.Sample;
import io.cloudweave.skill.SkillQuality.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.*;

/** Recheck source eligibility and reviewer independence on every read, vote and publication. */
@Component
record CandidateQuery(
        JdbcTemplate db, Catalog catalog, Identities identities, Json json, LearningRuns learning) {
    record Evidence(
            Experience.Candidate row,
            StudioSpec.Learning plan,
            String evaluator,
            List<String> contributors,
            String sources) {}

    private record Review(
            String path, int samples, List<String> contributors, String sources,
            String published, boolean live, boolean veto, int open, int approvals,
            UUID exam, UUID run, String evaluator, boolean current, String snapshot, String labels) {}

    private static final String SQL = """
            with evidence as (
                select path,count(*) n,jsonb_agg(id) sources,jsonb_agg(distinct actor) authors
                from jsonb_to_recordset(?::jsonb) as r(id uuid,path text,actor text)
                group by path
                having count(*)>=? and count(*)*cardinality(string_to_array(path,','))>=?
                order by n desc,path limit ?
            )
            select e.*,d.state,d.published_ref,t.id exam,t.evaluator,t.snapshot,t.run_id,t.labels,
                e.sources @> t.sources and not jsonb_exists(e.authors,t.evaluator) as valid_sources,
                v.approvals,v.veto,b.unresolved,h.enabled as live
            from evidence e
            left join cw_skill_review d on d.project=? and d.release_id=? and d.path=e.path
            left join cw_resource h on h.project=d.project and h.kind='SKILL'
                and h.resource_key=split_part(d.published_ref,'@',1)
            left join cw_skill_exam t on t.project=? and t.release_id=? and t.path=e.path and t.current_exam
            cross join lateral (select count(*) filter(where approve) approvals,bool_or(not approve) veto
                from cw_skill_vote where exam=t.id) v
            cross join lateral (select count(*) unresolved from cw_skill_feedback
                where project=? and release_id=? and path=e.path and state='OPEN') b
            order by e.n desc,e.path
            """;

    record Detail(String question, boolean apply, String predicted) {}

    List<Detail> details(Actor actor, String key, UUID exam) {
        actor.manage();
        identities.fresh(actor);
        var release = catalog.version(actor, Json.key(key), null);
        record Labels(UUID run, Boolean[] values) {}
        var labels = db.query("""
                select run_id,labels from cw_skill_exam
                where id=? and current_exam and project=? and release_id=?
                """, (r, n) -> new Labels(r.getObject(1, UUID.class), json.read(r.getString(2), Boolean[].class)),
                exam, actor.project(), release.id()).stream().findFirst().orElseThrow(Fault::missing);
        var response = learning.results(actor, key, release.id(), Map.of(exam, labels.run()), true)
                .stream().filter(r -> labels.run().equals(r.run())).findFirst().orElseThrow(Fault::missing);
        if (!"completed".equals(response.status()) || response.questions() == null
                || response.questions().length != labels.values().length) throw Fault.missing();
        var details = new ArrayList<Detail>();
        for (int i = 0; i < labels.values().length; i++) {
            String answer = i < response.predictions().length ? response.predictions()[i] : null;
            details.add(new Detail(response.questions()[i], labels.values()[i], answer));
        }
        return List.copyOf(details);
    }

    // Apply confirmed complaints before limiting to 2,000 samples. The cursor preserves tied timestamps.
    List<Sample> samples(Actor actor, String key, UUID release) {
        var result = new ArrayList<Sample>();
        LearningRuns.Cursor after = null;
        while (true) {
            var page = learning.recent(actor, key, release, after);
            if (page.isEmpty()) break;
            var ids = page.stream().map(Sample::id).toArray(UUID[]::new);
            var excluded = new HashSet<>(db.queryForList("""
                    select run_id from cw_skill_feedback where project=? and release_id=?
                      and state='CONFIRMED' and run_id=any(?::uuid[])
                    """, UUID.class, actor.project(), release, ids));
            for (Sample sample : page) {
                if (!excluded.contains(sample.id())) result.add(sample);
                if (result.size() == LearningRuns.MAX_SOURCES) return result;
            }
            if (page.size() < LearningRuns.PAGE) break;
            var next = page.getLast().cursor();
            if (next.equals(after)) throw Fault.conflict("学习样本游标未前进");
            after = next;
        }
        return result;
    }

    List<Evidence> load(Actor actor, String key) {
        actor.manage();
        identities.fresh(actor);
        var release = catalog.version(actor, Json.key(key), null);
        var spec = release.spec();
        var plan = spec.studio() == null ? null : spec.studio().learning();
        if (plan == null) return List.of();
        var project = actor.project();
        var id = release.id();
        var sources = samples(actor, key, id);
        if (sources.isEmpty()) return List.of();
        var reviews = db.query(SQL, (r, n) -> new Review(
                        r.getString("path"), r.getInt("n"), List.of(json.read(r.getString("authors"), String[].class)),
                        r.getString("sources"), r.getString("published_ref"), r.getBoolean("live"),
                        "REJECTED".equals(r.getString("state")) || r.getBoolean("veto"),
                        r.getInt("unresolved"), r.getInt("approvals"), r.getObject("exam", UUID.class),
                        r.getObject("run_id", UUID.class), r.getString("evaluator"), r.getBoolean("valid_sources"),
                        r.getString("snapshot"), r.getString("labels")),
                json.write(sources), plan.minRuns(), plan.minCalls(), LearningRuns.MAX_EXAMS,
                project, id, project, id, project, id);
        var exams = new HashMap<UUID, UUID>();
        for (Review review : reviews) {
            if (review.exam() != null) exams.put(review.exam(), review.run());
        }
        var results = new HashMap<UUID, LearningRuns.Result>();
        if (!exams.isEmpty()) {
            for (var item : learning.results(actor, key, id, exams, false))
                results.put(item.run(), item);
        }
        return reviews.stream().map(review ->
                read(review, key, id, spec, plan, results.get(review.run()))).toList();
    }

    private Evidence read(Review review, String key, UUID release, AgentSpec spec,
                          StudioSpec.Learning plan, LearningRuns.Result result) {
        var steps = List.of(review.path().split(","));
        var profile = Experience.derive(key, steps);
        profile.validate(key, spec);
        Score score = null;
        String state = "PENDING";
        if (review.published() != null) state = review.live() ? "PUBLISHED" : "SUSPENDED";
        else if (review.veto()) state = "REJECTED";
        else if (review.open() > 0) state = "PAUSED";
        else if (review.exam() != null) {
            if (!review.current() || result == null
                    || !profile.equals(json.read(review.snapshot(), SkillProfile.class))) {
                state = "STALE";
            } else if ("completed".equals(result.status())) {
                score = SkillQuality.grade(plan, review.path(),
                        json.read(review.labels(), Boolean[].class), result.predictions());
                state = !score.passed() ? "FAILED"
                        : review.approvals() >= plan.reviewers() ? "APPROVED" : "REVIEW";
            } else {
                state = Set.of("queued", "running").contains(result.status()) ? "EVALUATING" : "FAILED";
            }
        }
        var quality = new Result(review.exam(), review.run(), review.approvals(),
                plan.reviewers(), review.open(), score);
        var row = new Experience.Candidate(release, review.path(), review.samples(),
                review.samples() * steps.size(), profile, state, review.published(), quality);
        return new Evidence(row, plan, review.evaluator(), review.contributors(), review.sources());
    }
}
