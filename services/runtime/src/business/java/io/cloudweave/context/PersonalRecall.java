package io.cloudweave.context;

import io.cloudweave.common.*;
import io.cloudweave.context.MemoryProfile.Personal;
import io.cloudweave.context.PersonalMemory.*;
import io.cloudweave.production.Guard;
import io.cloudweave.runtime.Execution;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

/** Cross-session, opt-in recall. Never send these notes to the shadow or embedding endpoint. */
@Service
record PersonalRecall(PersonalEntries memory, JdbcTemplate db, Json json, Guard guard) {
    record Selection(String note, int tokens, List<Entry> entries) {}

    static final Selection EMPTY = new Selection("", 0, List.of());

    Selection find(Execution e, MemoryProfile profile, int usedTokens, int usedChars) {
        if (profile == null || profile.personal() == null || !PersonalMemory.eligible(e.actor))
            return EMPTY;
        var run = e.task.run();
        int tokens = Math.min(profile.personal().tokens(), profile.tokenBudget() - usedTokens);
        int chars = e.spec.limits().historyChars() - usedChars;
        if (tokens < 12
                || chars < 10
                || !Boolean.TRUE.equals(
                        db.queryForObject(
                                "select flow_id is null from cw_run where id=?",
                                Boolean.class,
                                run.runId()))) return EMPTY;
        var all = memory.entries(e.actor, run.agentKey(), run.releaseId());
        var chosen =
                select(
                        all,
                        e.task.input().message(),
                        run.conversationId(),
                        profile.personal(),
                        tokens,
                        chars);
        if (chosen.entries.isEmpty()) return EMPTY;
        for (var item : chosen.entries) guard.check(e.actor, item.question(), null);
        // Bind every revision and document before use. Revocation or correction during selection
        // must fail closed. History inherits the same flat links in later turns.
        var refs =
                chosen.entries.stream()
                        .map(x -> Map.of("memoryId", x.id(), "revision", x.revision()))
                        .toList();
        int updated =
                db.update(
                        """
with selected as (
select m.*,r.context_sources,r.citations from cw_personal_memory m join cw_run r on r.id=m.source_run where
"""
                                + PersonalEntries.ACTIVE
                                + """
and (m.review_at is null or m.review_at>statement_timestamp())
and exists(select 1 from jsonb_array_elements(?::jsonb) link where (link->>'memoryId')::uuid=m.id
and (link->>'revision')::bigint=m.revision)
), docs as (
select distinct jsonb_build_object('sourceId',c->>'sourceId') doc from selected s,
lateral jsonb_array_elements(s.citations||s.context_sources) c where jsonb_exists(c,'sourceId')
), refs as (select ?::jsonb||coalesce(jsonb_agg(doc),'[]') as items from docs)
update cw_run r set context_sources=r.context_sources||refs.items from refs
where r.id=? and r.status='running' and r.flow_id is null and (select count(*) from selected)=?
and jsonb_array_length(r.context_sources||refs.items)<=256
and cw_live_sources(r.project,r.context_sources||refs.items)
""",
                        e.actor.project(),
                        e.actor.client(),
                        e.actor.user(),
                        run.agentKey(),
                        run.releaseId(),
                        json.write(refs),
                        json.write(refs),
                        run.runId(),
                        refs.size());
        if (updated != 1) throw Fault.conflict("个人记忆已变化或依赖超过上限");
        return chosen;
    }

    static Selection select(
            List<Entry> entries,
            String question,
            UUID conversation,
            Personal settings,
            int tokens,
            int chars) {
        var overlap = TermOverlap.query(question, settings.minTerms());
        var scores = new LinkedHashMap<Entry, Double>();
        for (var entry : entries) {
            if (entry.reviewRequired()
                    || entry.conversation().equals(conversation)
                    || !MemoryGuard.eligible(entry.question())) continue;
            if (entry.kind() == Kind.PREFERENCE) {
                if (settings.preferences()) scores.put(entry, 2d);
                continue;
            }
            double score = overlap.similarity(entry.question());
            if (score > 0) scores.put(entry, score);
        }
        var ranked =
                scores.keySet().stream()
                        .sorted(
                                Comparator.comparingDouble((Entry item) -> scores.get(item))
                                        .reversed())
                        .toList();
        var used = new ArrayList<Entry>();
        String note = "";
        for (var item : ranked) {
            String line =
                    note
                            + (item.kind() == Kind.PREFERENCE ? "【本人偏好】" : "【历史情景，需核实】")
                            + item.question()
                            + "\n";
            if (line.length() > chars || ContextWindow.tokens(line) + 4 > tokens) continue;
            note = line;
            used.add(item);
            if (used.size() == settings.topK()) break;
        }
        return used.isEmpty()
                ? EMPTY
                : new Selection(note, ContextWindow.tokens(note) + 4, List.copyOf(used));
    }
}
