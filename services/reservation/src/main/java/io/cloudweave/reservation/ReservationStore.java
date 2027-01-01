package io.cloudweave.reservation;

import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;

import static io.cloudweave.reservation.ReservationStore.State.*;

/** One resource manager's ledger. No cross-database SQL, no external calls in a local transaction. */
final class ReservationStore implements AutoCloseable {
    enum State { HELD, CONFIRMED, READY, CANCELLED, RELEASED }

    record Key(String project, UUID run, String xid) {
        Key {
            validate(project, run);
            if (xid == null || xid.isBlank() || xid.length() > 256) {
                throw new IllegalArgumentException("Missing or invalid transaction ID");
            }
        }
    }

    record Entry(Key key, long tokens, State state, boolean releasing) {}

    static final RowMapper<Entry> ENTRY = (rs, row) -> new Entry(
            new Key(rs.getString("project"), rs.getObject("run_id", UUID.class), rs.getString("xid")),
            rs.getLong("tokens"), State.valueOf(rs.getString("state")), rs.getBoolean("release_requested"));

    /** The participant supplies admission rules. Callbacks must not perform I/O under the project lock. */
    interface Policy {
        String domain();
        long units(long tokens);
        Set<State> countedStates();
        boolean permits(Pool pool, long used, long units);
    }

    record Pool(Long limit, OffsetDateTime until, OffsetDateTime databaseTime) {
        OptionalLong currentLimit() {
            return limit != null && (until == null || until.isAfter(databaseTime))
                    ? OptionalLong.of(limit) : OptionalLong.empty();
        }
    }

    private final HikariDataSource pool;
    private final JdbcTemplate db;
    private final NamedParameterJdbcTemplate totals;
    private final TransactionTemplate local;
    private final Policy policy;

    ReservationStore(HikariDataSource pool, Policy policy) {
        this.pool = pool;
        this.policy = policy;
        this.db = new JdbcTemplate(pool);
        this.totals = new NamedParameterJdbcTemplate(db);
        this.local = new TransactionTemplate(new DataSourceTransactionManager(pool));
        local.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        local.setTimeout(5);
        db.setQueryTimeout(5);
        Flyway.configure().dataSource(pool).locations("classpath:reservation/ddl")
                .table("cw_reservation_history").load().migrate();
        db.update("insert into cw_reservation_owner(domain) values (?) on conflict do nothing", policy.domain());
        if (!policy.domain().equals(db.queryForObject("select domain from cw_reservation_owner", String.class))) {
            throw new IllegalStateException("Participants require separate reservation databases");
        }
    }

    JdbcTemplate ledger() {
        return db;
    }

    static void validate(String project, UUID run) {
        if (project == null || project.isBlank() || project.length() > 64 || run == null) {
            throw new IllegalArgumentException("Missing or invalid project or run");
        }
    }

    Optional<Entry> winner(String project, UUID run) {
        validate(project, run);
        return db.query("""
                select * from cw_reservation where project=? and run_id=? and state<>'CANCELLED'
                """, ENTRY, project, run).stream().findFirst();
    }

    Optional<Entry> lookup(Key key) {
        return db.query("""
                select * from cw_reservation where project=? and run_id=? and xid=?
                """, ENTRY, key.project(), key.run(), key.xid()).stream().findFirst();
    }

    private Pool lockProject(String project) {
        db.update("insert into cw_reservation_pool(project) values (?) on conflict do nothing", project);
        return Objects.requireNonNull(db.queryForObject("""
                select capacity_limit, limit_until, clock_timestamp() as database_time
                from cw_reservation_pool where project=? for update
                """, (rs, row) -> new Pool(rs.getObject("capacity_limit", Long.class),
                rs.getObject("limit_until", OffsetDateTime.class),
                rs.getObject("database_time", OffsetDateTime.class)), project));
    }

    private long sum(String project, Set<State> states) {
        return Objects.requireNonNull(totals.queryForObject("""
                select coalesce(sum(units), 0) from cw_reservation
                where project=:project and state in (:states)
                """, Map.of("project", project, "states", states.stream().map(State::name).toList()), Long.class));
    }

    boolean hold(Key key, long branchId, long tokens) {
        long units = policy.units(tokens);
        if (units <= 0) return false;
        return Boolean.TRUE.equals(local.execute(status -> {
            Pool locked = lockProject(key.project());
            Entry previous = lookup(key).orElse(null);
            if (previous != null) {
                return previous.tokens() == tokens && previous.state() == HELD;
            }
            if (winner(key.project(), key.run()).isPresent()) return false;
            long used = sum(key.project(), policy.countedStates());
            if (!policy.permits(locked, used, units)) return false;
            insert(key, branchId, tokens, units, HELD);
            return true;
        }));
    }

    private void insert(Key key, long branchId, long tokens, long units, State state) {
        db.update("""
                insert into cw_reservation(project,run_id,xid,branch_id,tokens,units,state)
                values (?,?,?,?,?,?,?)
                """, key.project(), key.run(), key.xid(), branchId, tokens, units, state.name());
    }

    boolean confirm(Key key) {
        if (advance(key, HELD, CONFIRMED)) return true;
        return lookup(key).map(e -> e.state() == CONFIRMED || e.state() == READY || e.state() == RELEASED)
                .orElse(false);
    }

    boolean cancel(Key key, long branchId) {
        return Boolean.TRUE.equals(local.execute(status -> {
            lockProject(key.project());
            Entry previous = lookup(key).orElse(null);
            if (previous == null) {
                // A delayed Try must not revive this XID, even if another XID owns this run.
                insert(key, branchId, 0, 0, CANCELLED);
                return true;
            }
            return previous.state() == CANCELLED || advance(key, HELD, CANCELLED);
        }));
    }

    private boolean advance(Key key, State from, State to) {
        return db.update("""
                update cw_reservation set state=?,changed_at=clock_timestamp()
                where project=? and run_id=? and xid=? and state=?
                """, to.name(), key.project(), key.run(), key.xid(), from.name()) == 1;
    }

    boolean release(Key key) {
        if (db.update("""
                update cw_reservation set state='RELEASED',changed_at=clock_timestamp()
                where project=? and run_id=? and xid=? and state in ('CONFIRMED','READY')
                """, key.project(), key.run(), key.xid()) == 1) return true;
        return lookup(key).map(e -> e.state() == RELEASED).orElse(false);
    }

    @Override
    public void close() {
        pool.close();
    }
}
