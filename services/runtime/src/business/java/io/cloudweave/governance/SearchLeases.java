package io.cloudweave.governance;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
public record SearchLeases(Admission admission, JdbcTemplate local) implements SearchAdmission {
    @Override
    public UUID acquire(Actor actor) {
        try {
            return admission.search(actor);
        } catch (Fault denied) {
            admission.denied(actor, "SEARCH", denied);
            throw denied;
        }
    }

    @Override
    public void release(Actor actor, UUID lease) {
        local.update("""
                update cw_admission set lease_until=null
                where id=? and project=? and actor=? and kind='SEARCH'
                """, lease, actor.project(), actor.user());
    }
}
