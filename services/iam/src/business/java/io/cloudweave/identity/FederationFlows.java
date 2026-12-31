package io.cloudweave.identity;

import io.cloudweave.common.Fault;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Objects;

/** Single-use across replicas, even when a later login check rolls back its own transaction. */
final class FederationFlows {
    record Proof(String verifier, String nonce) {}

    private final JdbcTemplate db;
    private final TransactionTemplate isolated;

    FederationFlows(JdbcTemplate db, PlatformTransactionManager tx) {
        this.db = db;
        isolated = new TransactionTemplate(tx);
        isolated.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    void issue(String state, String binding, Proof proof) {
        isolated.executeWithoutResult(
                status -> {
                    db.update("delete from cw_oidc_flow where expires_at <= clock_timestamp()");
                    int added =
                            db.update(
                                    """
insert into cw_oidc_flow(state_hash, binding_hash, verifier, nonce, expires_at)
select ?, ?, ?, ?, clock_timestamp() + interval '5 minutes'
where (select count(*) from cw_oidc_flow) < 2048
""",
                                    Credential.digest(state),
                                    Credential.digest(binding),
                                    proof.verifier(),
                                    proof.nonce());
                    if (added != 1) throw new Fault(429, "LOGIN_BUSY", "待验证的请求过多，请稍后再试");
                });
    }

    Proof consume(String state, String binding) {
        return Objects.requireNonNull(
                isolated.execute(
                        status ->
                                db
                                        .query(
                                                """
delete from cw_oidc_flow
where state_hash=? and binding_hash=? and expires_at > clock_timestamp()
returning verifier, nonce
""",
                                                (r, i) -> new Proof(r.getString(1), r.getString(2)),
                                                Credential.digest(state),
                                                Credential.digest(binding))
                                        .stream()
                                        .findFirst()
                                        .orElseThrow(Federation::denied)));
    }
}
