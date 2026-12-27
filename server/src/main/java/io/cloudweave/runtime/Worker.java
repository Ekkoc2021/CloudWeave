package io.cloudweave.runtime;

import io.cloudweave.catalog.Catalog;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.Identities;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.*;

@Component
public class Worker {
    private static final Logger log = LoggerFactory.getLogger(Worker.class);
    private final Map<UUID, Thread> threads = new ConcurrentHashMap<>();
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore capacity;
    private final GraphRunner runner;
    private final Identities access;
    private final RunStore store;
    private final Catalog catalog;
    private final boolean enabled;
    private final boolean immediate;
    private final java.util.concurrent.atomic.AtomicBoolean waking =
            new java.util.concurrent.atomic.AtomicBoolean();
    private final io.cloudweave.production.Drain drain;
    private final io.cloudweave.governance.ProjectRules rules;

    Worker(
            GraphRunner runner,
            Identities access,
            RunStore store,
            io.cloudweave.production.Drain drain,
            Catalog catalog,
            io.cloudweave.governance.ProjectRules rules,
            @Value("${cw.workers:6}") int workers,
            @Value("${cw.worker-wake:true}") boolean immediate,
            @Value("${cw.worker-enabled:true}") boolean enabled) {
        this.runner = runner;
        this.drain = drain;
        this.access = access;
        this.store = store;
        this.catalog = catalog;
        this.rules = rules;
        this.immediate = immediate;
        this.enabled = enabled;
        this.capacity = new Semaphore(workers);
    }

    // Called after the admission transaction returns. A missed wake-up is recovered by poll().
    void wake() {
        if (!enabled || !immediate || pool.isShutdown() || !waking.compareAndSet(false, true))
            return;
        try {
            pool.execute(
                    () -> {
                        try {
                            poll();
                        } finally {
                            waking.set(false);
                        }
                    });
        } catch (RejectedExecutionException shutdown) {
            waking.set(false);
        }
    }

    @Scheduled(fixedDelayString = "${cw.queue-poll-ms:200}")
    public void poll() {
        if (!enabled) return;
        while (capacity.tryAcquire()) {
            if (!drain.acquire()) {
                capacity.release();
                return;
            }
            boolean accepted = false;
            try {
                var task = store.claim();
                if (task.isEmpty()) return;
                pool.execute(() -> execute(task.get()));
                accepted = true;
            } finally {
                if (!accepted) {
                    capacity.release();
                    drain.release();
                }
            }
        }
    }

    private void execute(Run.Task task) {
        var run = task.run();
        UUID id = run.runId();
        threads.put(id, Thread.currentThread());
        try {
            var actor =
                    access.resolve(task.project(), task.client(), task.user(), task.authUntil());
            var spec = catalog.version(actor, run.agentKey(), run.releaseId()).spec();
            var e = new Execution(task, actor, spec, (k, p) -> store.emit(id, k, p));
            e.configure(rules.current(actor.project()).config());
            runner.run(e);
            access.fresh(actor);
            catalog.version(actor, run.agentKey(), run.releaseId());
            store.complete(id, e.answer, e.citations);
        } catch (Exception ex) {
            Thread.interrupted();
            Fault fault = new Fault(502, "EXECUTION_FAILED", "模型或工具调用失败，请查看运行记录");
            for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
                if (cause instanceof Fault known) {
                    fault = known;
                    break;
                }
            }
            var error = fault.problem();
            log.warn(
                    "run={} trace={} code={} errorType={}",
                    id,
                    error.traceId(),
                    error.code(),
                    ex.getClass().getSimpleName());
            store.fail(id, error);
        } finally {
            threads.remove(id);
            drain.release();
            capacity.release();
        }
    }

    @Scheduled(fixedDelay = 1000)
    public void expire() {
        if (!enabled) return;
        store.expireIdle();
        store.stopped(threads.keySet()).forEach(this::interrupt);
        for (var id : store.expired()) {
            store.fail(id, new Fault(504, "TIMEOUT", "运行超时").problem());
            interrupt(id);
        }
    }

    void interrupt(UUID id) {
        Thread active = threads.get(id);
        if (active != null) active.interrupt();
    }

    @PreDestroy
    void stop() throws InterruptedException {
        pool.shutdown();
        if (!pool.awaitTermination(15, TimeUnit.SECONDS)) pool.shutdownNow();
    }
}
