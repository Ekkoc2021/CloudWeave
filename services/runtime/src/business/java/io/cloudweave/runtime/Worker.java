package io.cloudweave.runtime;

import io.cloudweave.catalog.CatalogPort;
import io.cloudweave.cluster.NodeRoles;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.Identities;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.*;

@Component
@io.cloudweave.cluster.RunsOn(io.cloudweave.cluster.NodeRoles.Role.RUN)
public class Worker {
    private static final Logger log = LoggerFactory.getLogger(Worker.class);
    private final Map<UUID, Thread> threads = new ConcurrentHashMap<>();
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    private final List<Slots> slots;
    private final GraphRunner runner;
    private final QualityJudge judge;
    private final Identities access;
    private final RunStore store;
    private final CatalogPort catalog;
    private final boolean enabled;
    private final boolean metrics;
    private final boolean immediate;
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
            @Value("${cw.worker-wake:true}") boolean immediate,
            @Value("${cw.worker-enabled:true}") boolean enabled,
            @Value("${cw.worker-metrics:true}") boolean metrics) {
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
        this.slots = partition(nodes.lane(), workers, assessmentWorkers);
    }

    record Slots(NodeRoles.Lane lane, Semaphore capacity) {}

    static List<Slots> partition(NodeRoles.Lane lane, int workers, int assessmentWorkers) {
        if (workers < 1 || assessmentWorkers < 0 || assessmentWorkers >= workers)
            throw new IllegalArgumentException("Require 0 <= cw.assessment-workers < cw.workers");
        if (assessmentWorkers == 0) return List.of(new Slots(lane, new Semaphore(workers)));
        if (lane != NodeRoles.Lane.ALL)
            throw new IllegalArgumentException("Dedicated nodes must not partition workers again");
        return List.of(
                new Slots(NodeRoles.Lane.ONLINE, new Semaphore(workers - assessmentWorkers)),
                new Slots(NodeRoles.Lane.ASSESSMENT, new Semaphore(assessmentWorkers)));
    }

    // Reserve before scheduling. One admitted run needs at most one speculative claim;
    // the scheduled drain covers cross-node submissions and missed wake-ups.
    void wake() {
        if (!enabled || !immediate) return;
        // HTTP wake-ups belong to the online queue. Assessments use their own poll permits.
        var slot = slots.getFirst();
        if (!slot.capacity().tryAcquire()) return;
        try {
            pool.execute(() -> claimReserved(slot));
        } catch (RejectedExecutionException shutdown) {
            slot.capacity().release();
        }
    }

    @Scheduled(fixedDelayString = "${cw.queue-poll-ms:200}")
    public void poll() {
        if (!enabled) return;
        for (var slot : slots) {
            while (slot.capacity().tryAcquire()) {
                if (!claimReserved(slot)) break;
            }
        }
    }

    // Transfer both permits to execute only after the pool accepts the task.
    private boolean claimReserved(Slots slot) {
        var lane = slot.lane();
        if (!drain.acquire()) {
            slot.capacity().release();
            return false;
        }
        boolean accepted = false;
        try {
            var task = lane == NodeRoles.Lane.ALL ? store.claim() : store.claim(lane);
            if (task.isEmpty()) return false;
            pool.execute(() -> execute(task.get(), slot));
            accepted = true;
            return true;
        } finally {
            if (!accepted) {
                slot.capacity().release();
                drain.release();
            }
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

    private void execute(Run.Task task, Slots slot) {
        var run = task.run();
        UUID id = run.runId();
        threads.put(id, Thread.currentThread());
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
            var e = new Execution(task, actor, spec, (k, p) -> store.emit(id, k, p));
            e.configure(rules.current(actor.project()).config());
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
            else boundary.release(actor, run);
            store.complete(id, e.answer, e.citations, task.assessment() ? null : e.learningPath());
        } catch (Exception ex) {
            Thread.interrupted();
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
            store.fail(id, error);
        } finally {
            if (reserved) {
                try {
                    boundary.release(task);
                } catch (RuntimeException delayed) {
                    log.warn("run={} reservation release deferred to reconciliation", id);
                }
            }
            threads.remove(id);
            drain.release();
            slot.capacity().release();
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

    @PreDestroy
    void stop() throws InterruptedException {
        pool.shutdown();
        if (!pool.awaitTermination(15, TimeUnit.SECONDS)) pool.shutdownNow();
    }
}
