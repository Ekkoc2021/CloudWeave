package io.cloudweave.model;

import io.cloudweave.assessment.UsageEvidence;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.MemberProfile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Component
record UsageEvidenceQuery(JdbcTemplate db) implements UsageEvidence {
    @Override
    public List<Charge> read(Actor actor, Set<UUID> runs) {
        actor.manage();
        if (actor.channel() == MemberProfile.Channel.DELEGATED) throw Fault.forbidden();
        if (runs == null || runs.isEmpty() || runs.size() > MAX_BATCH || runs.stream().anyMatch(Objects::isNull))
            throw Fault.invalid("无效的计费核验批次");
        return db.query("""
                select run_id,model,revision,input_rate,output_rate,sum(cost_nano),
                       bool_and(basis='REPORTED'),bool_or(origin='CHAT'),
                       bool_and(decision='ALLOW' and outcome='OK')
                from cw_usage
                where project=? and run_id=any(?::uuid[])
                group by run_id,model,revision,input_rate,output_rate
                """, (r, n) -> new Charge(r.getObject(1, UUID.class), r.getString(2), r.getLong(3),
                        r.getLong(4), r.getLong(5), r.getLong(6), r.getBoolean(7),
                        r.getBoolean(8), r.getBoolean(9)), actor.project(), runs.toArray(UUID[]::new));
    }
}
