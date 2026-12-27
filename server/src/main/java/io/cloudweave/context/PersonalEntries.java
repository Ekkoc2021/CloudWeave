package io.cloudweave.context;

import io.cloudweave.context.PersonalMemory.*;
import io.cloudweave.identity.Actor;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.*;

@Component
record PersonalEntries(JdbcTemplate db) {
    // A pin is the user's own statement, independent of previous answers. Retain every document
    // dependency but do not re-import an earlier version of the very same preference.
    static final String DOCS =
            """
coalesce((select jsonb_agg(jsonb_build_object('sourceId',e->>'sourceId'))
from jsonb_array_elements(r.citations||r.context_sources) e where jsonb_exists(e,'sourceId')),'[]'::jsonb)
""";
    static final String SCOPE =
            " project=? and client=? and actor=? and agent_key=? and release_id=? ";
    static final String ACTIVE =
            """
m.project=? and m.client=? and m.actor=? and m.agent_key=? and m.release_id=?
and m.removed_at is null and m.expires_at>statement_timestamp()
and r.project=m.project and r.client=m.client and r.actor=m.actor and r.agent_key=m.agent_key and r.release_id=m.release_id
and r.flow_id is null and r.status='completed' and r.forgotten_at is null and r.memory_eligible is not false
""";
    private static final String LIST =
            """
            select m.id,m.slot,m.kind,m.revision,m.source_run,r.conversation_id,m.expires_at,
            case when cw_live_sources(m.project,
            """
                    + DOCS
                    + """
                    ) then r.request->>'message' end as question
                    from cw_personal_memory m join cw_run r on r.id=m.source_run where
                    """
                    + ACTIVE
                    + " order by m.changed_at desc,m.id limit 64";

    List<Entry> entries(Actor a, String agent, UUID release) {
        return db.query(
                LIST,
                (r, i) ->
                        new Entry(
                                r.getObject("id", UUID.class),
                                r.getString("slot"),
                                Kind.valueOf(r.getString("kind")),
                                r.getLong("revision"),
                                r.getObject("source_run", UUID.class),
                                r.getObject("conversation_id", UUID.class),
                                r.getString("question"),
                                r.getTimestamp("expires_at").toInstant()),
                a.project(),
                a.client(),
                a.user(),
                agent,
                release);
    }
}
