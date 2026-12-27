package io.cloudweave.example;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** JDK-only checks. The HTTP target is a transient IPv4 loopback endpoint. */
public final class SubmissionBudgetCheck {
    private static final Duration WAIT = Duration.ofSeconds(5);

    public static void main(String[] args) throws Exception {
        boundaries();
        interrupted();
        loopback();
    }

    private static void boundaries() throws Exception {
        for (double fraction : new double[] {0, -1, 1.01, Double.NaN}) {
            try {
                new SubmissionBudget(100, 3000, fraction, 8, 16);
                throw new AssertionError("invalid rate accepted");
            } catch (IllegalArgumentException expected) {
                // expected
            }
        }
        var single = new SubmissionBudget(100, 3000, .9, 1, 0);
        var first = single.acquire(WAIT);
        expectTimeout(single, WAIT);
        first.close();
        first.close();
        try (var ignored = single.acquire(WAIT)) {
            expectTimeout(single, WAIT);
        }
        var lowRpm = new SubmissionBudget(100, 1, 1, 1, 1);
        try (var ignored = lowRpm.acquire(WAIT)) {
            expectTimeout(lowRpm, Duration.ofMillis(20));
        }
        expectTimeout(lowRpm, Duration.ofMillis(20));
        expectTimeout(single, Duration.ZERO);
        System.out.println("PASS invalid rate, backlog, idempotent close, RPM and deadlines");
    }

    private static void expectTimeout(SubmissionBudget budget, Duration timeout) throws Exception {
        try (var ignored = budget.acquire(timeout)) {
            throw new AssertionError("deadline ignored");
        } catch (TimeoutException expected) {
            // expected
        }
    }

    private static void interrupted() throws Exception {
        var budget = new SubmissionBudget(100, 3000, .9, 1, 1);
        var ready = new CountDownLatch(1);
        var outcome = new AtomicReference<Exception>();
        try (var first = budget.acquire(WAIT)) {
            var worker =
                    new Thread(
                            () -> {
                                ready.countDown();
                                try (var ignored = budget.acquire(WAIT)) {
                                    throw new AssertionError("permit leaked");
                                } catch (Exception e) {
                                    outcome.set(e);
                                }
                            });
            worker.start();
            if (!ready.await(3, TimeUnit.SECONDS)) throw new AssertionError("worker not ready");
            worker.interrupt();
            worker.join(3000);
            if (!(outcome.get() instanceof InterruptedException))
                throw new AssertionError("interrupt lost", outcome.get());
        }
        try (var next = budget.acquire(WAIT)) {
            System.out.println("PASS interruption returns queue and concurrency slots");
        }
    }

    private static void loopback() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 64);
        var requests = Executors.newFixedThreadPool(8);
        var handlers = Executors.newFixedThreadPool(8);
        var ports = ConcurrentHashMap.<Integer>newKeySet();
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        server.setExecutor(handlers);
        server.createContext(
                "/synthetic",
                exchange -> {
                    try (exchange) {
                        ports.add(exchange.getRemoteAddress().getPort());
                        peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                        try {
                            TimeUnit.MILLISECONDS.sleep(60);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } finally {
                            active.decrementAndGet();
                        }
                        exchange.sendResponseHeaders(204, -1);
                    }
                });
        server.start();
        try {
            var origin =
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/synthetic");
            var client =
                    HttpClient.newBuilder()
                            .version(HttpClient.Version.HTTP_1_1)
                            .proxy(HttpClient.Builder.NO_PROXY)
                            .connectTimeout(WAIT)
                            .build();
            var request = HttpRequest.newBuilder(origin).timeout(WAIT).GET().build();
            var budget = new SubmissionBudget(100, 3000, .9, 8, 8);
            var calls = new ArrayList<Future<Void>>();
            long start = System.nanoTime();
            for (int i = 0; i < 90; i++) {
                calls.add(
                        requests.submit(
                                () -> {
                                    try (var ignored = budget.acquire(WAIT)) {
                                        var response =
                                                client.send(
                                                        request,
                                                        HttpResponse.BodyHandlers.discarding());
                                        if (response.statusCode() != 204)
                                            throw new IOException("unexpected status");
                                    }
                                    return null;
                                }));
            }
            for (var result : calls) result.get(10, TimeUnit.SECONDS);
            long elapsed = System.nanoTime() - start;
            if (elapsed < 89 * 1_000_000_000L / 45 || peak.get() > 8 || ports.size() >= 90)
                throw new AssertionError("rate, concurrency or HTTP reuse");
            System.out.printf(
                    "PASS 90 loopback HTTP requests in %d ms, peak %d, ports %d%n",
                    elapsed / 1_000_000, peak.get(), ports.size());
        } finally {
            server.stop(0);
            requests.shutdownNow();
            handlers.shutdownNow();
        }
    }
}
