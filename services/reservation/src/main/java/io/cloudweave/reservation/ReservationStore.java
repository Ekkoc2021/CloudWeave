package io.cloudweave.reservation;

import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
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

    private static final RowMapper<Entry> ENTRY = (rs, row) -> new Entry(
            new Key(rs.getString("project"), rs.getObject("run_id", UUID.class), rs.getString("xid")),
            rs.getLong("tokens"), State.valueOf(rs.getString("state")), rs.getBoolean("release_requested"));

    private final HikariDataSource pool;
    private final JdbcTemplate db;
    private final TransactionTemplate local;
    private final long capacity;

    ReservationStore(HikariDataSource pool, String domain, long capacity) {
        this.pool = pool;
        this.capacity = capacity;
        this.db = new JdbcTemplate(pool);
        this.local = new TransactionTemplate(new DataSourceTransactionManager(pool));
        local.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        local.setTimeout(5);
        db.setQueryTimeout(5);
        Flyway.configure().dataSource(pool).locations("classpath:reservation/ddl")
                .table("cw_reservation_history").load().migrate();
        db.update("insert into cw_reservation_owner(domain) values (?) on conflict do nothing", domain);
        if (!domain.equals(db.queryForObject("select domain from cw_reservation_owner", String.class))) {
            throw new IllegalStateException("Runtime and Model require separate reservation databases");
        }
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

    private long lockProject(String project) {
        db.update("insert into cw_reservation_pool(project) values (?) on conflict do nothing", project);
        return Objects.requireNonNull(db.queryForObject("""
                select case when capacity_limit is not null and (limit_until is null or limit_until > clock_timestamp())
                    then least(capacity_limit, ?) else ? end
                from cw_reservation_pool where project=? for update
                """, Long.class, capacity, capacity, project));
    }

    boolean hold(Key key, long branchId, long tokens, long units) {
        if (units <= 0 || tokens <= 0 || units > capacity) return false;
        return Boolean.TRUE.equals(local.execute(status -> {
            long limit = lockProject(key.project());
            Entry previous = lookup(key).orElse(null);
            if (previous != null) {
                return previous.tokens() == tokens && previous.state() == HELD;
            }
            if (winner(key.project(), key.run()).isPresent()) return false;
            long used = Objects.requireNonNull(db.queryForObject("""
                    select coalesce(sum(units), 0) from cw_reservation
                    where project=? and state in ('HELD','CONFIRMED','READY')
                    """, Long.class, key.project()));
            if (used > limit - units) return false;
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

    boolean markReady(Key key) {
        db.update("""
                update cw_reservation set state='READY',changed_at=clock_timestamp()
                where project=? and run_id=? and xid=? and state='CONFIRMED' and not release_requested
                """, key.project(), key.run(), key.xid());
        return lookup(key).map(e -> e.state() == READY && !e.releasing()).orElse(false);
    }

    private boolean advance(Key key, State from, State to) {
        return db.update("""
                update cw_reservation set state=?,changed_at=clock_timestamp()
                where project=? and run_id=? and xid=? and state=?
                """, to.name(), key.project(), key.run(), key.xid(), from.name()) == 1;
    }

    boolean requestRelease(Key key) {
        return db.update("""
                update cw_reservation set release_requested=true,changed_at=clock_timestamp()
                where project=? and run_id=? and xid=? and state in ('CONFIRMED','READY')
                """, key.project(), key.run(), key.xid()) == 1;
    }

    boolean release(Key key) {
        if (db.update("""
                update cw_reservation set state='RELEASED',changed_at=clock_timestamp()
                where project=? and run_id=? and xid=? and state in ('CONFIRMED','READY')
                """, key.project(), key.run(), key.xid()) == 1) return true;
        return lookup(key).map(e -> e.state() == RELEASED).orElse(false);
    }

    List<Entry> recoveryBatch() {
        // Rotate active runs even when the oldest ones are still healthy. A crash never loses a record.
        return db.query("""
                with batch as (
                  select project,run_id,xid from cw_reservation
                  where state in ('CONFIRMED','READY')
                  order by checked_at limit 32 for update skip locked
                )
                update cw_reservation r set checked_at=clock_timestamp()
                from batch where r.project=batch.project and r.run_id=batch.run_id and r.xid=batch.xid
                returning r.*
                """, ENTRY);
    }

    @Override
    public void close() {
        pool.close();
    }
}
