package io.cloudweave.knowledge;

import java.util.UUID;
import io.cloudweave.identity.Actor;
import org.springframework.jdbc.core.JdbcTemplate;

@org.springframework.stereotype.Component
public record RunCitations(JdbcTemplate db) implements CitationHistory {
    public boolean cited(Actor a, UUID id) {
        return db.queryForObject(
                                """
select exists(select 1 from cw_run where project=? and client=? and actor=? and status='completed'
and citations @> jsonb_build_array(jsonb_build_object('sourceId',?::text)))
""",
                                Boolean.class,
                                a.project(),
                                a.client(),
                                a.user(),
                                id.toString());
    }
}
