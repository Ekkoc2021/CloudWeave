package io.cloudweave.context;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.*;

@Component
public class SqlContext implements ContextProvider {
    private final JdbcTemplate db;

    public SqlContext(JdbcTemplate db) {
        this.db = db;
    }

    record Frame(UUID id, Turn turn) {}

    record History(List<Frame> frames, int excluded) {}

    // Newest first. No stale citation or purged content may enter a summary or a shadow.
    History history(Scope scope, int turns, int days) {
        var actor = scope.actor();
        var recent =
                db.query(
                        """
select id,request->>'message',answer,memory_eligible,
       cw_live_sources(project,citations) and cw_live_sources(project,context_sources) as live
from cw_run where project=? and client=? and actor=? and agent_key=? and conversation_id=?
and release_id=? and status='completed' and forgotten_at is null
and (?=0 or created_at>=clock_timestamp()-?*interval '1 day')
order by created_at desc,id desc limit ?
""",
                        (rs, n) -> {
                            if (!rs.getBoolean("live")
                                    || Boolean.FALSE.equals(rs.getObject("memory_eligible")))
                                return null;
                            var turn = new Turn(rs.getString(2), rs.getString(3));
                            if (!MemoryGuard.eligible(turn.question())
                                    || !MemoryGuard.eligible(turn.answer())) return null;
                            return new Frame(rs.getObject(1, UUID.class), turn);
                        },
                        actor.project(),
                        actor.client(),
                        actor.user(),
                        scope.agentKey(),
                        scope.conversationId(),
                        scope.releaseId(),
                        days,
                        days,
                        turns);
        var safe = recent.stream().filter(Objects::nonNull).toList();
        return new History(safe, recent.size() - safe.size());
    }

    @Override
    public List<Turn> recall(Scope scope, int turns, int maxChars) {
        if (turns <= 0) return List.of();
        return legacy(history(scope, turns, 0).frames(), maxChars);
    }

    static List<Turn> legacy(List<Frame> frames, int maxChars) {
        var result = new ArrayDeque<Turn>();
        for (var frame : frames) {
            var pair = frame.turn();
            maxChars -= pair.question().length() + pair.answer().length();
            if (maxChars < 0) break;
            result.addFirst(pair);
        }
        return List.copyOf(result);
    }
}
