package io.cloudweave.evaluation;

import io.cloudweave.common.*;
import io.cloudweave.evaluation.EvalModel.*;
import io.cloudweave.identity.Actor;
import io.cloudweave.knowledge.Knowledge;
import io.cloudweave.knowledge.RagMode;
import io.cloudweave.runtime.Run;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.*;

/** Only accepts run IDs obtained from the checked internal job, never from a replay. */
@Component
record EvalCapture(JdbcTemplate db, Knowledge knowledge, Json json) {
    private record Event(String kind, Map<String, Object> values) {}

    private record Usage(long tokens, long cost) {}

    private Usage usage(UUID id) {
        return db.queryForObject(
                """
select coalesce(sum(input_tokens::bigint+output_tokens),0), coalesce(sum(cost_nano),0)
from cw_usage where run_id=?
""",
                (rs, i) -> new Usage(rs.getLong(1), rs.getLong(2)),
                id);
    }

    String prompt(Question q, Run target, Rubric rubric) {
        // Never include the trace, tool payloads, credentials or personal memory in judge input.
        Map<String, Object> input =
                new LinkedHashMap<>(
                        Map.of(
                                "question",
                                q.message(),
                                "reference",
                                q.reference(),
                                "expected",
                                q.expected(),
                                "forbidden",
                                q.forbidden(),
                                "shouldAbstain",
                                q.abstain(),
                                "answer",
                                target.answer()));
        if (rubric != null)
            input.put("rubric", Map.of("instruction", rubric.instruction(), "role", rubric.role()));
        String message = json.write(input);
        if (message.length() > 16000) throw new Fault(422, "JUDGE_INPUT_TOO_LARGE", "裁判输入超过限制");
        return message;
    }

    boolean budgetUsed(UUID id, long left) {
        return usage(id).cost() >= left;
    }

    @SuppressWarnings("unchecked")
    Trace trace(Actor a, Question q, Run target, Run judge) {
        UUID id = target.runId();
        List<Event> events =
                db.query(
                        """
select kind,data from cw_event where run_id=? and kind in ('studio.prepare','studio.tool','studio.evidence') order by seq
""",
                        (rs, i) ->
                                new Event(
                                        rs.getString("kind"),
                                        json.read(rs.getString("data"), Map.class)),
                        id);
        var tools = new ArrayList<String>();
        var skills = new ArrayList<String>();
        var sources = new ArrayList<String>();
        var contexts = new ArrayList<String>();
        for (var event : events) {
            switch (event.kind()) {
                case "studio.tool" -> tools.add((String) event.values().get("name"));
                case "studio.prepare" -> skills.addAll((List<String>) event.values().get("skills"));
                case "studio.evidence" -> {
                    for (String ref : (List<String>) event.values().get("ids")) {
                        var source = knowledge.source(a, UUID.fromString(ref));
                        sources.add(source.kb() + "/" + source.documentKey());
                        contexts.add(source.excerpt());
                    }
                }
                default -> throw new IllegalStateException("unknown evaluation signal");
            }
        }
        var t = usage(id);
        var j = judge == null ? new Usage(0, 0) : usage(judge.runId());
        long ms =
                db.queryForObject(
                        "select greatest(0,round(extract(epoch from"
                                + " finished_at-created_at)*1000))::bigint from cw_run where id=?",
                        Long.class,
                        id);
        return new Trace(
                q.id(),
                target.answer() == null ? "" : target.answer(),
                sources,
                contexts,
                tools,
                skills,
                null,
                RagMode.refused(target.answer()),
                ms,
                Math.addExact(t.tokens(), j.tokens()),
                Math.addExact(t.cost(), j.cost()),
                target.status(),
                id);
    }

    // Keep identifiers, decisions and costs, not a second archive of business text.
    static Trace summary(Trace t) {
        return new Trace(
                t.id(),
                "",
                t.sources(),
                List.of(),
                t.tools(),
                t.skills(),
                null,
                t.abstained(),
                t.latencyMs(),
                t.tokens(),
                t.costNano(),
                t.status(),
                t.runId());
    }
}
