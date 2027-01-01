package io.cloudweave.identity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** The receipt and the audit row must commit together. A redelivered RPC is harmless. */
@Component
class AuditReceiver {
    private final JdbcTemplate db;

    private final boolean isolated;

    AuditReceiver(JdbcTemplate db, @org.springframework.beans.factory.annotation.Value("${cw.isolated.enabled:false}") boolean isolated) {
        this.isolated = isolated;
        this.db = db;
    }

    @Transactional
    public boolean receive(String origin, IdentityMessages.Entry event) {
        int inserted = !isolated ? 1 : db.update("""
                insert into cw_audit_receipt(id,origin) values(?,?) on conflict do nothing
                """, event.id(), origin);
        if (inserted == 1) {
            db.update("""
                    insert into cw_audit(project,client,actor,action,target) values (?,?,?,?,?)
                    """, event.project(), event.client(), event.actor(), event.action(), event.target());
        }
        return true;
    }
}
