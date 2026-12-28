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
        p.peakMeter = Math.max(p.peakMeter, nanos);
    }

    public static Map<String, Long> snapshot() {
        RunProbe p = LIVE.get();
        if (p == null) return Map.of();
        return Map.of(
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
                p.peakMeter / 1000);
    }

    public void close() {
        LIVE.remove();
    }
}
