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

    @Override
    public List<Turn> recall(Scope scope, int turns, int maxChars) {
        if (turns <= 0) return List.of();
        var actor = scope.actor();
        var recent =
                db.query(
                        """
select request->>'message',answer from cw_run
where project=? and client=? and actor=? and agent_key=? and conversation_id=?
and release_id=? and status='completed' and cw_live_sources(project,citations) order by created_at desc limit ?
""",
                        (rs, n) -> new Turn(rs.getString(1), rs.getString(2)),
                        actor.project(),
                        actor.client(),
                        actor.user(),
                        scope.agentKey(),
                        scope.conversationId(),
                        scope.releaseId(),
                        turns);
        var result = new ArrayDeque<Turn>();
        for (var pair : recent) {
            maxChars -= pair.question().length() + pair.answer().length();
            if (maxChars < 0) break;
            result.addFirst(pair);
        }
        return List.copyOf(result);
    }
}
