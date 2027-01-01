package io.cloudweave.reservation;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static io.cloudweave.reservation.ReservationStore.Key;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIfEnvironmentVariable(named = "CW_RESERVATION_TEST_PG_PORT", matches = "[0-9]{1,5}")
class LedgerDatabaseTest {
    private HikariDataSource pool() {
        var pool = new HikariDataSource();
        pool.setJdbcUrl(Fixture.url("m"));
        pool.setUsername("cw_tcc_test_m");
        pool.setPassword(Fixture.password("m"));
        return pool;
    }

    @Test
    void projectLockSerializesTwoContendersAndLeavesAnotherProjectIndependent() throws Exception {
        try (var store = new ReservationStore(pool(), new ModelTokenPolicy(8));
             var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var project = "race-" + UUID.randomUUID();
            var first = new Key(project, UUID.randomUUID(), "first");
            var second = new Key(project, UUID.randomUUID(), "second");
            var independent = new Key(project + "-other", first.run(), first.xid());
            var start = new CyclicBarrier(2);
            var a = threads.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return store.hold(first, 1, 5);
            });
            var b = threads.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return store.hold(second, 2, 5);
            });
            assertThat(a.get(10, TimeUnit.SECONDS)).isNotEqualTo(b.get(10, TimeUnit.SECONDS));
            assertThat(store.hold(independent, 3, 8)).isTrue();
            assertThat(store.cancel(independent, 3)).isTrue();
            assertThat(store.cancel(first, 1)).isTrue();
            assertThat(store.cancel(second, 2)).isTrue();
        }
    }

    @Test
    void projectLimitCanOnlyTightenAndExpiredFreezeDoesNotBlock() {
        var pool = pool();
        try (var store = new ReservationStore(pool, new ModelTokenPolicy(8))) {
            JdbcTemplate db = new JdbcTemplate(pool);
            var project = "cap-" + UUID.randomUUID();
            var first = new Key(project, UUID.randomUUID(), "cap");
            var second = new Key(project, UUID.randomUUID(), "next");
            db.update("insert into cw_reservation_pool(project,capacity_limit) values (?,4)", project);
            assertThat(store.hold(first, 1, 5)).isFalse();
            assertThat(store.hold(first, 1, 4)).isTrue();
            db.update("""
                    update cw_reservation_pool set capacity_limit=0,change_id=?,
                    limit_until=clock_timestamp()+interval '5 minutes' where project=?
                    """, UUID.randomUUID(), project);
            assertThat(store.hold(first, 1, 4)).isTrue();
            assertThat(store.hold(second, 2, 1)).isFalse();
            db.update("""
                    update cw_reservation_pool set limit_until=clock_timestamp()-interval '1 second'
                    where project=?
                    """, project);
            assertThat(store.hold(second, 2, 4)).isTrue();
            db.update("""
                    update cw_reservation_pool set capacity_limit=5000,change_id=null,limit_until=null where project=?
                    """, project);
            assertThat(store.hold(new Key(project, UUID.randomUUID(), "overflow"), 3, 1)).isFalse();
            assertThat(store.cancel(first, 1)).isTrue();
            assertThat(store.cancel(second, 2)).isTrue();
        }
    }

    @Test
    void sameDatabaseCannotServeBothDomains() {
        try (var model = new ReservationStore(pool(), new ModelTokenPolicy(8));
             var other = pool()) {
            assertThatThrownBy(() -> new ReservationStore(other, new RuntimeSlotPolicy(1)))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("separate");
        }
    }
}
