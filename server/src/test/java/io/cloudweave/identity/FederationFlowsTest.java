package io.cloudweave.identity;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.common.Fault;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.concurrent.*;

@SpringBootTest(
        properties = {
            "cw.worker-enabled=false",
            "cw.model.chat-key=integration-test-only",
            "cw.clients[0].project=window",
            "cw.clients[0].client=test",
            "cw.clients[0].user=user",
            "cw.clients[0].token=test-placeholder-for-window-lab-00001",
            "cw.clients[0].admin=true"
        })
@EnabledIfEnvironmentVariable(named = "CW_DB_TEST", matches = "true")
class FederationFlowsTest {
    @Autowired JdbcTemplate db;
    @Autowired PlatformTransactionManager tx;
    private final String state = Federation.digest(UUID.randomUUID().toString());
    private final String binding = Federation.digest(UUID.randomUUID().toString());
    private final FederationFlows.Proof proof = new FederationFlows.Proof("fixture", "test");

    @AfterEach
    void removeOwnState() {
        db.update("delete from cw_oidc_flow where state_hash=?", Credential.digest(state));
    }

    @Test
    void twoReplicasOnlyRedeemOnceAndForeignBrowserCannotConsume() throws Exception {
        var first = new FederationFlows(db, tx);
        var second = new FederationFlows(db, tx);
        first.issue(state, binding, proof);
        assertThatThrownBy(() -> second.consume(state, "different")).isInstanceOf(Fault.class);
        var gate = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var attempts = new ArrayList<Future<Boolean>>();
            for (var replica : List.of(first, second)) {
                attempts.add(
                        executor.submit(
                                () -> {
                                    gate.await();
                                    try {
                                        assertThat(replica.consume(state, binding))
                                                .isEqualTo(proof);
                                        return true;
                                    } catch (Fault denied) {
                                        assertThat(denied.status).isEqualTo(401);
                                        return false;
                                    }
                                }));
            }
            gate.countDown();
            assertThat(
                            List.of(
                                    attempts.getFirst().get(10, TimeUnit.SECONDS),
                                    attempts.getLast().get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void failedLoginDoesNotBringAConsumedStateBack() {
        var flows = new FederationFlows(db, tx);
        flows.issue(state, binding, proof);
        new TransactionTemplate(tx)
                .executeWithoutResult(
                        status -> {
                            assertThat(flows.consume(state, binding)).isEqualTo(proof);
                            status.setRollbackOnly();
                        });
        assertThatThrownBy(() -> flows.consume(state, binding)).isInstanceOf(Fault.class);
    }

    @Test
    void expiredBeforeExchange() {
        var flows = new FederationFlows(db, tx);
        flows.issue(state, binding, proof);
        db.update(
                "update cw_oidc_flow set expires_at=clock_timestamp() where state_hash=?",
                Credential.digest(state));
        assertThatThrownBy(() -> flows.consume(state, binding)).isInstanceOf(Fault.class);
    }
}
