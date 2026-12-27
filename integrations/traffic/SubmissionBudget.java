package io.cloudweave.example;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Local pacing for one caller's allocated share of a project. Use one instance across threads. Hold
 * a permit until the entire run finishes, including event delivery and result verification.
 */
public final class SubmissionBudget {
    private final Semaphore outstanding;
    private final Semaphore inFlight;
    private final ReentrantLock clock = new ReentrantLock(true);
    private final long spacingNanos;
    private long nextStart = System.nanoTime();

    /** The fraction includes headroom and this process's share of the rate limits. */
    public SubmissionBudget(int qps, int rpm, double fraction, int concurrency, int backlog) {
        if (qps <= 0
                || rpm <= 0
                || !(fraction > 0 && fraction <= 1)
                || concurrency <= 0
                || backlog < 0
                || backlog > Integer.MAX_VALUE - concurrency)
            throw new IllegalArgumentException("Invalid caller budget");
        double interval = Math.max(1_000_000_000d / qps, 60_000_000_000d / rpm) / fraction;
        if (interval >= Long.MAX_VALUE) throw new IllegalArgumentException("Rate too small");
        spacingNanos = (long) Math.ceil(interval);
        outstanding = new Semaphore(concurrency + backlog);
        inFlight = new Semaphore(concurrency, true);
    }

    public Permit acquire(Duration wait) throws InterruptedException, TimeoutException {
        long limit = wait.toNanos();
        if (limit <= 0) throw new TimeoutException("No time left for admission");
        long start = System.nanoTime();
        if (!outstanding.tryAcquire()) throw new TimeoutException("Local queue full");
        boolean reserved = false;
        boolean admitted = false;
        try {
            reserved = inFlight.tryAcquire(remaining(start, limit), TimeUnit.NANOSECONDS);
            if (!reserved || !clock.tryLock(remaining(start, limit), TimeUnit.NANOSECONDS))
                throw new TimeoutException("Local admission expired");
            try {
                // Only the head waits for the clock. A pause never accumulates burst credits.
                long delay;
                while ((delay = nextStart - System.nanoTime()) > 0) {
                    if (delay >= remaining(start, limit))
                        throw new TimeoutException("Next start exceeds caller deadline");
                    TimeUnit.NANOSECONDS.sleep(delay);
                }
                remaining(start, limit);
                if (Thread.interrupted()) throw new InterruptedException();
                nextStart = System.nanoTime() + spacingNanos;
                var permit = new Permit();
                admitted = true;
                return permit;
            } finally {
                clock.unlock();
            }
        } finally {
            if (!admitted) {
                if (reserved) inFlight.release();
                outstanding.release();
            }
        }
    }

    private static long remaining(long start, long limit) throws TimeoutException {
        long left = limit - (System.nanoTime() - start);
        if (left <= 0) throw new TimeoutException("Local admission expired");
        return left;
    }

    public final class Permit implements AutoCloseable {
        private final AtomicBoolean open = new AtomicBoolean(true);

        private Permit() {}

        @Override
        public void close() {
            if (open.compareAndSet(true, false)) {
                inFlight.release();
                outstanding.release();
            }
        }
    }
}
