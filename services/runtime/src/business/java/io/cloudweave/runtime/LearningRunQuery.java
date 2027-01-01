package io.cloudweave.runtime;

import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.MemberProfile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Component
record LearningRunQuery(JdbcTemplate db, Json json, RunStore store) implements LearningRuns {
    @Override
    public List<Sample> recent(Actor actor, String key, UUID release, Cursor after) {
        actor.manage();
        Timestamp finish = after == null ? null : Timestamp.from(after.finished());
        return db.query("""
                select r.id, r.learning_path, r.actor, r.finished_at
                from cw_run r
                where r.project=? and r.agent_key=? and r.release_id=? and r.status='completed'
                  and r.learning_path is not null and r.forgotten_at is null and r.memory_eligible is not false
                  and r.finished_at>now()-interval '30 days'
                  and (?::timestamptz is null or r.finished_at<? or (r.finished_at=? and r.id>?))
                  and (r.flow_id is null or exists(select from cw_flow f where f.id=r.flow_id
                      and f.project=r.project and f.status='COMPLETED' and f.erased_at is null))
                  and cw_live_sources(r.project,r.citations) and cw_live_sources(r.project,r.context_sources)
                order by r.finished_at desc, r.id limit ?
                """, (r, n) -> new Sample(r.getObject(1, UUID.class), r.getString(2), r.getString(3),
                        r.getTimestamp(4).toInstant()), actor.project(), Json.key(key), release,
                finish, finish, finish, after == null ? null : after.id(), PAGE);
    }

    @Override
    public List<Result> results(Actor actor, String key, UUID release, Map<UUID, UUID> exams, boolean details) {
        actor.manage();
        if (exams == null || exams.isEmpty() || exams.size() > MAX_EXAMS || details && exams.size() != 1)
            throw Fault.invalid("技能评测批次越界");
        // Only the reserved qa:<exam> namespace may reveal a management-authored question list.
        return db.query("""
                select r.id,r.status,
                    case when r.status='completed' then r.answer end,
                    case when ? and r.status='completed' then (r.request->>'message')::jsonb->'questions' end
                from jsonb_each_text(?::jsonb) exam
                join cw_run r on r.id=exam.value::uuid and r.idem_key='qa:'||exam.key
                where r.project=? and r.agent_key=? and r.release_id=?
                  and r.assessment and r.forgotten_at is null
                """, (r, n) -> new Result(r.getObject(1, UUID.class), r.getString(2),
                        r.getString(3) == null ? null : json.read(r.getString(3), String[].class),
                        r.getString(4) == null ? null : json.read(r.getString(4), String[].class)),
                details, json.write(exams), actor.project(), Json.key(key), release);
    }

    @Override
    public boolean overlaps(Actor actor, String key, UUID release, List<String> canonical) {
        actor.manage();
        if (canonical == null || canonical.isEmpty() || canonical.size() > 12)
            throw Fault.invalid("题量不足或超限");
        return Boolean.TRUE.equals(db.queryForObject("""
                select exists(select from cw_run where project=? and agent_key=? and release_id=?
                  and learning_path is not null and finished_at>now()-interval '30 days' and forgotten_at is null
                  and regexp_replace(lower(normalize(request->>'message',NFKC)),'[[:space:]]','','g')
                      in (select jsonb_array_elements_text(?::jsonb)))
                """, Boolean.class, actor.project(), Json.key(key), release, json.write(canonical)));
    }

    @Override
    public Learned learned(Actor actor, UUID run) {
        if (actor.channel() == MemberProfile.Channel.DELEGATED) throw Fault.forbidden();
        return store.learned(actor, run);
    }
}
