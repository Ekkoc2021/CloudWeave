package io.cloudweave.compat;

import org.apache.seata.core.context.RootContext;
import org.apache.seata.core.model.GlobalStatus;
import org.apache.seata.tm.api.GlobalTransactionContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.time.Duration;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterAll;

import static io.cloudweave.compat.ProbeLedger.State.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Real TC, two separately registered branches in one client JVM. Requires a disposable local TC. */
@EnabledIfEnvironmentVariable(named = "CW_COMPAT_TC_PORT", matches = "[0-9]{1,5}")
@SpringBootTest(classes = TccCoordinatorTest.Config.class)
class TccCoordinatorTest {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    // Seata scans concrete bean definitions. A factory method hid this action from its scanner.
    @Import(ProbeLedger.Action.class)
    static class Config {
        @Bean
        ProbeLedger ledger() {
            return new ProbeLedger();
        }
    }

    @Autowired ReservationAction reservations;
    @Autowired ProbeLedger ledger;

    // Only record XIDs created here. Never assume that an entire coordinator is empty.
    private static final Set<String> XIDS = ConcurrentHashMap.newKeySet();

    @AfterAll
    static void verifyCoordinatorCleanup() throws Exception {
        if (System.getenv("CW_AUDIT_TC_URL") != null && !XIDS.isEmpty()) {
            CoordinatorAudit.awaitCleanup(XIDS);
        }
    }

    @Test
    void commitsBothHoldsAndRejectsNewTransactionForSameRun() throws Exception {
        String id = UUID.randomUUID().toString();
        assertThat(submit(id, 20)).isEqualTo(GlobalStatus.Committed);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(ledger.find(id + ":slot").state()).isEqualTo(CONFIRMED);
            assertThat(ledger.find(id + ":budget").state()).isEqualTo(CONFIRMED);
        });
        var original = ledger.find(id + ":slot");
        var budget = ledger.find(id + ":budget");
        assertThat(budget.xid()).isEqualTo(original.xid());
        assertThat(budget.amount()).isEqualTo(20);
        assertThat(submit(id, 20)).isEqualTo(GlobalStatus.Rollbacked);
        assertThat(ledger.find(id + ":slot")).isEqualTo(original);
        assertThat(ledger.find(id + ":budget")).isEqualTo(budget);
        assertThat(RootContext.getXID()).isNull();
    }

    @Test
    void rejectedBudgetReleasesHeldSlot() throws Exception {
        String id = UUID.randomUUID().toString();
        assertThat(submit(id, 101)).isEqualTo(GlobalStatus.Rollbacked);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(ledger.find(id + ":slot").state()).isEqualTo(CANCELLED);
            assertThat(ledger.find(id + ":budget").state()).isEqualTo(CANCELLED);
            assertThat(ledger.find(id + ":budget").amount()).isZero();
            assertThat(ledger.find(id + ":slot").amount()).isEqualTo(1);
        });
        assertThat(RootContext.getXID()).isNull();
    }

    private GlobalStatus submit(String id, int tokens) throws Exception {
        var tx = GlobalTransactionContext.createNew();
        tx.begin(15000, "cw-compat-tcc");
        XIDS.add(tx.getXid());
        boolean accepted;
        try {
            assertThat(RootContext.getXID()).isNotBlank().isEqualTo(tx.getXid());
            if (System.getenv("CW_AUDIT_TC_URL") != null) {
                CoordinatorAudit.requireActive(tx.getXid());
            }
            accepted = reservations.hold(null, id + ":slot", 1)
                    && reservations.hold(null, id + ":budget", tokens);
        } catch (Exception | AssertionError failure) {
            tx.rollback();
            throw failure;
        }
        if (accepted) tx.commit();
        else tx.rollback();
        return tx.getLocalStatus();
    }
}
