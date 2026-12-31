package io.cloudweave.reservation;

import org.apache.seata.core.context.RootContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Duration;
import java.util.UUID;

import static io.cloudweave.reservation.ReservationStore.State.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** Use an isolated local TC and two empty, disposable databases. The observer is test-only. */
@EnabledIfEnvironmentVariable(named = "CW_RESERVATION_TEST_TC_PORT", matches = "[0-9]{1,5}")
class TwoProcessTest {
    @Test
    @Timeout(120)
    void reserveCompensateAndRecover() throws Exception {
        try (var model = new ModelPipe()) {
            model.start();
            try (var runtime = Fixture.application(true).initializers(context ->
                    context.getBeanFactory().registerSingleton("remote", model)).run()) {
                assertThat(runtime.getBeansOfType(ModelBudget.class)).isEmpty();
                var admission = runtime.getBean(Admission.class);
                var store = runtime.getBean(ReservationStore.class);
                var recovery = runtime.getBean(ReservationRecovery.class);
                var primary = runtime.getBean(JdbcTemplate.class);
                var project = "line-" + UUID.randomUUID();
                verifyLedger(store, project);

                UUID run = UUID.randomUUID();
                assertThat(admission.acquire(project, run, 8)).isTrue();
                var key = store.winner(project, run).orElseThrow().key();
                assertThat(store.lookup(key).orElseThrow().state()).isEqualTo(READY);
                assertThat(observeModel(key)).isEqualTo("CONFIRMED");
                assertThat(admission.acquire(project, run, 8)).isTrue();
                assertThat(admission.acquire(project, run, 7)).isFalse();
                assertThat(model.release(project, run, "wrong-xid")).isFalse();
                assertThat(model.release(project + "2", run, key.xid())).isFalse();
                assertThat(admission.acquire(project, UUID.randomUUID(), 1)).isFalse();
                assertThat(RootContext.getXID()).isNull();
                recovery.recover();
                assertThat(store.lookup(key).orElseThrow().state()).isEqualTo(READY);

                model.loseReleaseReply = true;
                admission.release(project, run);
                assertThat(store.lookup(key).orElseThrow().releasing()).isTrue();
                assertThat(observeModel(key)).isEqualTo("RELEASED");
                model.loseReleaseReply = false;
                model.close();
                model.start();
                recovery.recover();
                assertThat(store.lookup(key).orElseThrow().state()).isEqualTo(RELEASED);
                admission.release(project, run);
                assertThat(admission.acquire(project, run, 8)).isFalse();

                UUID second = UUID.randomUUID();
                assertThat(admission.acquire(project, second, 9)).isFalse();
                awaitRollback(project, second);
                model.loseTryReply = true;
                UUID third = UUID.randomUUID();
                assertThatThrownBy(() -> admission.acquire(project, third, 3))
                        .isInstanceOf(IllegalStateException.class);
                model.loseTryReply = false;
                awaitRollback(project, third);
                assertThat(RootContext.getXID()).isNull();

                assertThat(admission.acquire(project, second, 7)).isTrue();
                var secondKey = store.winner(project, second).orElseThrow().key();
                primary.update("insert into cw_run values (?,?,'failed')", second, project);
                recovery.recover();
                assertThat(observeModel(secondKey)).isEqualTo("RELEASED");
                assertThat(store.lookup(secondKey).orElseThrow().state()).isEqualTo(RELEASED);
                System.out.println("TCC verified two JVMs project=" + project + " first=" + run + " second=" + second);
            }
        }
    }

    private void verifyLedger(ReservationStore store, String project) {
        UUID run = UUID.randomUUID();
        var key = new ReservationStore.Key(project, run, "original");
        var other = new ReservationStore.Key(project, run, "replay");
        assertThat(store.cancel(other, 1)).isTrue();
        assertThat(store.cancel(other, 1)).isTrue();
        assertThat(store.hold(other, 1, 1, 1)).isFalse();
        assertThat(store.hold(key, 2, 5, 1)).isTrue();
        assertThat(store.hold(key, 2, 5, 1)).isTrue();
        assertThat(store.hold(key, 2, 6, 1)).isFalse();
        assertThat(store.confirm(key)).isTrue();
        assertThat(store.confirm(key)).isTrue();
        assertThat(store.cancel(key, 2)).isFalse();
        assertThat(store.cancel(other, 1)).isTrue();
        assertThat(store.release(key)).isTrue();
        assertThat(store.confirm(key)).isTrue();
    }

    private JdbcTemplate observer(String suffix) {
        return new JdbcTemplate(new DriverManagerDataSource(Fixture.url(suffix),
                "cw_tcc_test_" + suffix, Fixture.password(suffix)));
    }

    private String observeModel(ReservationStore.Key key) {
        return observer("m").queryForObject("""
                select state from cw_reservation where project=? and run_id=? and xid=?
                """, String.class, key.project(), key.run(), key.xid());
    }

    private void awaitRollback(String project, UUID run) {
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            String xid = observer("r").queryForObject("""
                    select xid from cw_reservation where project=? and run_id=? and state='CANCELLED'
                    """, String.class, project, run);
            assertThat(observeModel(new ReservationStore.Key(project, run, xid))).isEqualTo("CANCELLED");
        });
    }
}
