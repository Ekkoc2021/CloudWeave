package io.cloudweave.runtime;

import io.cloudweave.catalog.CatalogPort;
import io.cloudweave.cluster.NodeRoles;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.Identities;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
@io.cloudweave.cluster.RunsOn(io.cloudweave.cluster.NodeRoles.Role.RUN)
public class Worker {
    private static final Logger log = LoggerFactory.getLogger(Worker.class);
    private final Map<UUID, Thread> threads = new ConcurrentHashMap<>();
    private final ExecutorService pool = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("cw-run-", 0).factory());
    private final List<Slots> slots;
    private final GraphRunner runner;
    private final QualityJudge judge;
    private final Identities access;
    private final RunStore store;
    private final CatalogPort catalog;
    private final boolean enabled;
    private final boolean metrics;
    private final boolean immediate;
    private final int prepareSeconds;
    private final int drainSeconds;
    private final io.cloudweave.production.Drain drain;
    private final io.cloudweave.governance.ProjectRulesPort rules;

    Worker(
            NodeRoles nodes,
            GraphRunner runner,
            QualityJudge judge,
            Identities access,
            RunStore store,
            io.cloudweave.production.Drain drain,
            CatalogPort catalog,
            io.cloudweave.governance.ProjectRulesPort rules,
            @Value("${cw.workers:6}") int workers,
            @Value("${cw.assessment-workers:0}") int assessmentWorkers,
            @Value("${cw.worker-claims:2}") int claims,
            @Value("${cw.worker-prepare-seconds:15}") int prepareSeconds,
            @Value("${cw.worker-drain-seconds:15}") int drainSeconds,
            @Value("${cw.worker-wake:true}") boolean immediate,
            @Value("${cw.worker-enabled:true}") boolean enabled,
            @Value("${cw.worker-metrics:true}") boolean metrics) {
        if (prepareSeconds < 1 || prepareSeconds > 120)
            throw new IllegalArgumentException("Require 1 <= cw.worker-prepare-seconds <= 120");
        if (drainSeconds < 1 || drainSeconds > 300)
            throw new IllegalArgumentException("Require 1 <= cw.worker-drain-seconds <= 300");
        this.prepareSeconds = prepareSeconds;
        this.drainSeconds = drainSeconds;
        this.metrics = metrics;
        this.runner = runner;
        this.judge = judge;
        this.drain = drain;
        this.access = access;
        this.store = store;
        this.catalog = catalog;
        this.rules = rules;
        this.immediate = immediate;
        this.enabled = enabled && nodes.has(NodeRoles.Role.RUN);
        this.slots = partition(nodes.lane(), workers, assessmentWorkers, claims);
    }

    // Separate the short JDBC claim budget from the much longer lifetime of a run.
    // A missed wake-up is a hint, never another in-memory queue of requests.
    record Slots(NodeRoles.Lane lane, Semaphore capacity, Semaphore claims, AtomicBoolean pending) {
        Slots(NodeRoles.Lane lane, int limit, int maxClaims) {
            this(lane, new Semaphore(limit), new Semaphore(Math.min(limit, maxClaims)), new AtomicBoolean());
        }
    }

    static List<Slots> partition(NodeRoles.Lane lane, int workers, int assessmentWorkers) {
        return partition(lane, workers, assessmentWorkers, 2);
    }

    static List<Slots> partition(NodeRoles.Lane lane, int workers, int assessmentWorkers, int claims) {
        if (claims < 1 || claims > 128)
            throw new IllegalArgumentException("Require 1 <= cw.worker-claims <= 128");
        if (workers < 1 || assessmentWorkers < 0 || assessmentWorkers >= workers)
            throw new IllegalArgumentException("Require 0 <= cw.assessment-workers < cw.workers");
        if (assessmentWorkers == 0) return List.of(new Slots(lane, workers, claims));
        if (lane != NodeRoles.Lane.ALL)
            throw new IllegalArgumentException("Dedicated nodes must not partition workers again");
        return List.of(
                new Slots(NodeRoles.Lane.ONLINE, workers - assessmentWorkers, claims),
                new Slots(NodeRoles.Lane.ASSESSMENT, assessmentWorkers, claims));
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void bind(MeterRegistry registry) {
        if (!enabled || !metrics) return;
        for (var slot : slots) {
            var tags = Tags.of("lane", slot.lane().name());
            registry.gauge("cw.worker.available", tags.and("budget", "execution"),
                    slot.capacity(), Semaphore::availablePermits);
            registry.gauge("cw.worker.available", tags.and("budget", "claim"),
                    slot.claims(), Semaphore::availablePermits);
        }
    }

    void wake() {
        if (!enabled || !immediate) return;
        var slot = slots.getFirst();
        if (slot.lane() != NodeRoles.Lane.ASSESSMENT) submit(slot, false);
    }

    @Scheduled(fixedDelayString = "${cw.queue-poll-ms:200}")
    public void poll() {
        if (!enabled) return;
        for (var slot : slots) submit(slot, true);
    }

    // Neither Spring's scheduler nor the HTTP request waits for JDBC. The accepted
    // virtual thread owns both the claim and the execution, including during shutdown.
    private void submit(Slots slot, boolean fill) {
        if (stopping() || !drain.accepting()) return;
        if (!slot.capacity().tryAcquire()) {
            slot.pending().set(true);
            return;
        }
        if (!slot.claims().tryAcquire()) {
            slot.pending().set(true);
            slot.capacity().release();
            return;
        }
        try {
            pool.execute(() -> consume(slot, fill));
        } catch (RejectedExecutionException shutdown) {
            slot.claims().release();
            slot.capacity().release();
        }
    }

    private void consume(Slots slot, boolean fill) {
        boolean admitted = false;
        try {
            Optional<RunStore.Preparation> task;
            try {
                if (stopping()) return;
                admitted = drain.acquire();
                if (!admitted) return;
                task = store.prepare(slot.lane(), prepareSeconds);
            } finally {
                slot.claims().release();
            }
            if (task.isEmpty()) return;
            // A full poll pipelines claims only while the durable queue has work.
            if (fill || slot.pending().getAndSet(false)) submit(slot, true);
            execute(task.get());
        } catch (RuntimeException failure) {
            log.warn("Worker lane={} unavailable errorType={}", slot.lane(), failure.getClass().getSimpleName());
        } finally {
            if (admitted) drain.release();
            slot.capacity().release();
            if (admitted && slot.pending().getAndSet(false)) submit(slot, true);
        }
    }

    public interface Boundary {
        io.cloudweave.identity.Actor resolve(Run.Task task);
        CatalogPort.Published release(io.cloudweave.identity.Actor actor, Run run);
        void acquire(Execution execution);
        void release(Run.Task task);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private Boundary boundary;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ObservationRegistry observations = ObservationRegistry.NOOP;

    private void execute(RunStore.Preparation lease) {
        var task = lease.task();
        var run = task.run();
        UUID id = run.runId();
        boolean started = false;
        boolean reserved = false;
        Observation observation = Observation.createNotStarted("cw.worker.run", observations)
                .highCardinalityKeyValue("cw.run.id", id.toString());
        try (var probe = metrics ? io.cloudweave.governance.RunProbe.begin() : null) {
            observation.start();
            var actor =
                    boundary == null
                            ? access.resolve(task.project(), task.client(), task.user(), task.authUntil())
                            : boundary.resolve(task);
            var spec = (boundary == null ? catalog.version(actor, run.agentKey(), run.releaseId())
                    : boundary.release(actor, run)).spec();
            var quota = rules.current(actor.project()).config();
            // Before this fence a replacement may repeat only read-only preparation.
            // TCC, inference, tool calls and event writes all follow the winning commit.
            if (Thread.currentThread().isInterrupted() || !store.start(lease)) return;
            started = true;
            threads.put(id, Thread.currentThread());
            task = lease.running();
            var e = new Execution(task, actor, spec, (k, p) -> store.emit(id, k, p));
            e.configure(quota);
            e.checkActive();
            if (boundary != null) {
                boundary.acquire(e);
                reserved = true;
                e.checkActive();
            }
            switch (task.purpose()) {
                case JUDGE -> judge.grade(e);
                case SKILL_ASSESSMENT -> judge.evaluate(e);
                case NORMAL, EVALUATION -> runner.run(e);
            }
            access.fresh(actor);
            if (boundary == null) catalog.version(actor, run.agentKey(), run.releaseId());
            else boundary.release(actor, task.run());
            store.complete(id, e.answer, e.citations, task.assessment() ? null : e.learningPath());
        } catch (Exception ex) {
            boolean interrupted = Thread.interrupted();
            if (!started && stopping() && (interrupted || ex instanceof InterruptedException)) return;
            Fault fault = new Fault(502, "EXECUTION_FAILED", "模型或工具调用失败，请查看运行记录");
            for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
                if (cause instanceof Fault known) {
                    fault = known;
                    break;
                }
            }
            observation.error(fault);
            var error = fault.problem();
            log.warn(
                    "run={} trace={} code={} errorType={}",
                    id,
                    error.traceId(),
                    error.code(),
                    ex.getClass().getSimpleName());
            if (started) store.fail(id, error);
            else store.failPreparation(lease, error);
        } finally {
            if (reserved) {
                try {
                    boundary.release(task);
                } catch (RuntimeException delayed) {
                    log.warn("run={} reservation release deferred to reconciliation", id);
                }
            }
            if (started) threads.remove(id, Thread.currentThread());
            observation.stop();
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AnswerArchive archive;

    @Scheduled(fixedDelay = 1000)
    public void expire() {
        if (!enabled) return;
        store.expireIdle();
        store.stopped(threads.keySet()).forEach(this::interrupt);
        for (var id : store.expired()) {
            store.fail(id, new Fault(504, "TIMEOUT", "运行超时").problem());
            interrupt(id);
        }
        if (archive != null) archive.maintain();
    }

    void interrupt(UUID id) {
        Thread active = threads.get(id);
        if (active != null) active.interrupt();
    }

    boolean stopping() {
        return pool.isShutdown();
    }

    @org.springframework.beans.factory.annotation.Autowired
    private ApplicationContext application;

    // Drain while the RPC clients and connection pool are still available. A child
    // (for example a management context) closing must not stop this application.
    @EventListener
    @Order(Ordered.HIGHEST_PRECEDENCE)
    void closing(ContextClosedEvent event) {
        if (event.getApplicationContext() != application) return;
        try {
            stop();
        } catch (InterruptedException interrupted) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @PreDestroy
    void stop() throws InterruptedException {
        if (stopping()) return;
        pool.shutdown();
        if (!pool.awaitTermination(drainSeconds, TimeUnit.SECONDS)) {
            pool.shutdownNow();
            if (!pool.awaitTermination(1, TimeUnit.SECONDS))
                log.warn("Worker drain deadline reached activeRuns={}", threads.size());
        }
    }
}
