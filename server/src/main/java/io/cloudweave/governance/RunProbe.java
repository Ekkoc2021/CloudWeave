package io.cloudweave.governance;

import java.lang.management.*;
import java.util.*;

/** Worker-thread intervals overlap. In particular GC is process-wide, not attribution. */
public final class RunProbe implements AutoCloseable {
    private static final ThreadLocal<RunProbe> LIVE = new ThreadLocal<>();
    private static final List<GarbageCollectorMXBean> COLLECTORS =
            ManagementFactory.getGarbageCollectorMXBeans();
    private final long startGc = gcMillis();
    private long borrow, peakBorrow, meter, peakMeter, leases, operations;

    private RunProbe() {}

    public static RunProbe begin() {
        RunProbe probe = new RunProbe();
        LIVE.set(probe);
        return probe;
    }

    private static long gcMillis() {
        long n = 0;
        for (var bean : COLLECTORS) n += Math.max(0, bean.getCollectionTime());
        return n;
    }

    static void connection(long nanos) {
        RunProbe p = LIVE.get();
        if (p == null) return;
        p.leases++;
        p.borrow += nanos;
        p.peakBorrow = Math.max(p.peakBorrow, nanos);
    }

    static void billing(long nanos) {
        RunProbe p = LIVE.get();
        if (p == null) return;
        p.operations++;
        p.meter += nanos;
        if (nanos > p.peakMeter) {
            p.peakMeter = nanos;
            // A compatible (unsegmented) call may supersede a measured call.
            p.peak = null;
        }
    }

    // Store the components of the same slowest call, not maxima from different operations.
    private record Peak(boolean reserve, long lockUs, long serverUs, long finishNanos) {
        void append(Map<String, Long> values) {
            values.put("peakIsReserve", reserve ? 1L : 0L);
            values.put("peakLockUs", lockUs);
            values.put("peakServerUs", serverUs);
            if (finishNanos >= 0) values.put("peakFinishUs", finishNanos / 1000);
        }
    }

    private Peak peak;

    private final Phase reserve = new Phase(), settle = new Phase();

    private static final class Phase {
        long count, lock, server, client, commit, peakLock, peakExtra;

        void record(long elapsed, long wait, long db, long finish) {
            count++;
            lock += wait;
            server += db;
            client += elapsed;
            commit += finish;
            peakLock = Math.max(peakLock, wait);
            peakExtra = Math.max(peakExtra, (elapsed - finish) / 1000 - db);
        }

        void append(Map<String, Long> map, String prefix) {
            if (count == 0) return;
            map.put(prefix + "Count", count);
            map.put(prefix + "LockUs", lock);
            map.put(prefix + "ServerUs", server);
            map.put(prefix + "ClientUs", client / 1000);
            map.put(prefix + "CommitUs", commit / 1000);
            map.put(prefix + "PeakLockUs", peakLock);
            map.put(prefix + "PeakExtraUs", peakExtra);
        }
    }

    static void measure(boolean book, long elapsed, long lockUs, long serverUs, long finish) {
        var probe = LIVE.get();
        if (probe == null) return;
        boolean slowest = elapsed > probe.peakMeter;
        billing(elapsed);
        if (slowest) probe.peak = new Peak(book, lockUs, serverUs, finish);
        (book ? probe.reserve : probe.settle)
                .record(elapsed, lockUs, serverUs, Math.max(0, finish));
    }

    public static Map<String, Long> snapshot() {
        RunProbe p = LIVE.get();
        if (p == null) return Map.of();
        Map<String, Long> metrics =
                new LinkedHashMap<>(
                        Map.of(
                                "gcMs",
                                Math.max(0, gcMillis() - p.startGc),
                                "acquires",
                                p.leases,
                                "acquireUs",
                                p.borrow / 1000,
                                "maxAcquireUs",
                                p.peakBorrow / 1000,
                                "billingOps",
                                p.operations,
                                "billingUs",
                                p.meter / 1000,
                                "maxBillingUs",
                                p.peakMeter / 1000));
        if (p.peak != null) p.peak.append(metrics);
        p.reserve.append(metrics, "reserve");
        p.settle.append(metrics, "settle");
        return metrics;
    }

    public void close() {
        LIVE.remove();
    }
}
