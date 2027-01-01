package io.cloudweave.runtime;

import com.zaxxer.hikari.HikariDataSource;

import jakarta.annotation.PreDestroy;

import org.postgresql.PGConnection;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;

import javax.sql.DataSource;

/**
 * Optional, lossy wake-up hints. No event content or authority crosses this channel. Polling
 * remains authoritative on queue overflow, disconnect and notification loss.
 */
@Component
public final class RunSignals implements SignalMonitor {
    private final DataSource source;
    private final boolean enabled;
    private final int relayMs;
    private final ArrayBlockingQueue<UUID> outgoing = new ArrayBlockingQueue<>(512);
    private final ConcurrentMap<UUID, Set<Watch>> readers = new ConcurrentHashMap<>();
    private final LongAdder dropped = new LongAdder(),
            reconnects = new LongAdder(),
            awakenings = new LongAdder();
    private volatile boolean connected;
    private volatile boolean stopping;
    private Thread listener;

    @org.springframework.beans.factory.annotation.Autowired
    RunSignals(
            DataSource source,
            @Value("${cw.events.notify-enabled:false}") boolean enabled,
            @Value("${cw.events.relay-ms:8}") int relayMs) {
        if (relayMs < 5 || relayMs > 50)
            throw new IllegalArgumentException("cw.events.relay-ms 应在 5–50 毫秒之间");
        this.relayMs = relayMs;
        this.source = source;
        this.enabled = enabled;
    }

    public record Status(
            boolean enabled,
            boolean connected,
            int pending,
            long dropped,
            long reconnects,
            long awakenings) {}

    public Status status() {
        return new Status(
                enabled,
                connected,
                outgoing.size(),
                dropped.sum(),
                reconnects.sum(),
                awakenings.sum());
    }

    final class Watch implements AutoCloseable {
        private final UUID id;
        private final Semaphore signal = new Semaphore(0);

        private Watch(UUID id) {
            this.id = id;
        }

        void await(int millis) throws InterruptedException {
            if (signal.tryAcquire(millis, TimeUnit.MILLISECONDS)) awakenings.increment();
        }

        @Override
        public void close() {
            readers.computeIfPresent(
                    id,
                    (key, set) -> {
                        set.remove(this);
                        return set.isEmpty() ? null : set;
                    });
        }
    }

    Watch subscribe(UUID id) {
        Watch watch = new Watch(id);
        readers.compute(
                id,
                (key, set) -> {
                    if (set == null) set = ConcurrentHashMap.newKeySet();
                    set.add(watch);
                    return set;
                });
        return watch;
    }

    void wake(UUID id) {
        var targets = readers.get(id);
        if (targets != null) for (var watch : targets) watch.signal.release();
    }

    void onTerminal(UUID id) {
        if (!enabled || !TransactionSynchronizationManager.isSynchronizationActive()) return;
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        wake(id);
                        if (!outgoing.offer(id)) dropped.increment();
                    }
                });
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (!enabled || !(source instanceof HikariDataSource pool) || pool.getMaximumPoolSize() < 4)
            return;
        listener = Thread.ofPlatform().daemon().name("cw-event-hints").start(() -> listen(pool));
    }

    private void listen(HikariDataSource pool) {
        while (!stopping) {
            try (Connection connection = pool.getConnection()) {
                try {
                    relay(connection);
                } finally {
                    connected = false;
                    // LISTEN is session state, never return it to the normal query pool.
                    pool.evictConnection(connection);
                }
            } catch (SQLException | RuntimeException unavailable) {
                if (!stopping) reconnects.increment();
            }
            if (!stopping) {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void relay(Connection c) throws SQLException {
        c.setAutoCommit(true);
        var pg = c.unwrap(PGConnection.class);
        try (var s = c.createStatement();
                var publish = c.prepareStatement("select pg_notify('cw_run_done',?)")) {
            s.execute("listen cw_run_done");
            connected = true;
            while (!stopping) {
                for (int n = 0; n < 64; n++) {
                    UUID id = outgoing.poll();
                    if (id == null) break;
                    publish.setString(1, id.toString());
                    publish.execute();
                }
                var batch = pg.getNotifications(relayMs);
                if (batch != null)
                    for (var notification : batch) {
                        try {
                            wake(UUID.fromString(notification.getParameter()));
                        } catch (IllegalArgumentException invalid) {
                            dropped.increment();
                        }
                    }
            }
        }
    }

    @PreDestroy
    void stop() throws InterruptedException {
        stopping = true;
        if (listener != null) {
            listener.interrupt();
            listener.join(1500);
        }
    }
}
