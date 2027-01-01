package io.cloudweave.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import io.cloudweave.assessment.ActiveProbes;
import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.MemberProfile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Only trusted judge runs can use the reserved ej: namespace. Never export their payloads. */
@Component
record ActiveProbeQuery(JdbcTemplate db, Json json) implements ActiveProbes {
    @Override
    public int inFlight(Actor actor, UUID retry) {
        actor.manage();
        if (actor.channel() == MemberProfile.Channel.DELEGATED) throw Fault.forbidden();
        if (retry == null) throw Fault.invalid("缺少研判编号");
        return db.query("""
                select request->>'message' from cw_run
                where project=? and assessment and status in ('queued','running')
                  and idem_key like 'ej:%:0' and forgotten_at is null
                  and not (client=? and actor=? and idem_key=?)
                """, rows -> {
            int count = 0;
            while (rows.next()) {
                var envelope = json.read(rows.getString(1), JsonNode.class);
                if (envelope.has("probe") && envelope.has("payload")) count++;
            }
            return count;
        }, actor.project(), actor.client(), actor.user(), "ej:" + retry + ":0");
    }
}
