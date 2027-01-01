package io.cloudweave.runtime;

import io.cloudweave.cluster.NodeRoles;
import io.cloudweave.cluster.NodeRoles.Lane;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.Identities;
import io.cloudweave.production.Drain;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(30)
class WorkerDispatchTest {
    private final RunStore store = mock(RunStore.class);
    private final Drain drain = mock(Drain.class);
    private final Identities identities = mock(Identities.class);
    private Worker worker;
    private final CountDownLatch unblock = new CountDownLatch(1);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private void start(Lane lane, int workers, int reserved) {
        var nodes = new NodeRoles(new MockEnvironment()
                .withProperty("cw.node.roles", "run")
                .withProperty("cw.node.lane", lane.name()));
        when(drain.accepting()).thenReturn(true);
        when(drain.acquire()).thenReturn(true);
        worker = new Worker(nodes, null, null, identities, store, drain, null, null,
                workers, reserved, 1, 15, 15, true, true, true);
        worker.bind(meters);
    }

    @AfterEach void stop() throws InterruptedException {
        unblock.countDown();
        if (worker != null) worker.stop();
        meters.close();
    }

    @Test void claimBudgetIsPerLaneAndCannotExceedItsExecutionCapacity() {
        var lanes = Worker.partition(Lane.ALL, 8, 1, 3);
        assertEquals(3, lanes.getFirst().claims().availablePermits());
        assertEquals(1, lanes.getLast().claims().availablePermits());
        assertThrows(IllegalArgumentException.class, () -> Worker.partition(Lane.ALL, 8, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> Worker.partition(Lane.ALL, 8, 0, 129));
    }

    @Test void onlyOwningContextCloseStopsDispatch() {
        start(Lane.ALL, 1, 0);
        var own = mock(ApplicationContext.class);
        ReflectionTestUtils.setField(worker, "application", own);
        worker.closing(new ContextClosedEvent(mock(ApplicationContext.class)));
        assertFalse(worker.stopping());
        worker.closing(new ContextClosedEvent(own));
        assertTrue(worker.stopping());
        worker.poll();
        worker.wake();
        verifyNoInteractions(store);
    }

    @Test void invalidLeaseAndDrainSettingsFailAtConstruction() {
        var nodes = new NodeRoles(new MockEnvironment().withProperty("cw.node.roles", "run"));
        assertThrows(IllegalArgumentException.class, () ->
                new Worker(nodes, null, null, identities, store, drain, null, null,
                        1, 0, 1, 0, 15, true, true, true));
        assertThrows(IllegalArgumentException.class, () ->
                new Worker(nodes, null, null, identities, store, drain, null, null,
                        1, 0, 1, 15, 301, true, true, true));
    }

    @Test void blockedOnlineClaimDoesNotHoldTheSchedulerOrAssessmentLane() throws Exception {
        start(Lane.ALL, 4, 1);
        var online = new CountDownLatch(1);
        var assessment = new CountDownLatch(1);
        var ref = new AtomicReference<Thread>();
        var attempts = new AtomicInteger();
        when(store.prepare(Lane.ONLINE, 15)).thenAnswer(call -> {
            attempts.incrementAndGet();
            ref.set(Thread.currentThread());
            online.countDown();
            unblock.await();
            return Optional.empty();
        });
        when(store.prepare(Lane.ASSESSMENT, 15)).thenAnswer(call -> {
            assessment.countDown();
            return Optional.empty();
        });
        worker.poll();
        assertTrue(online.await(3, TimeUnit.SECONDS));
        assertTrue(assessment.await(3, TimeUnit.SECONDS));
        assertTrue(ref.get().isVirtual());
        worker.wake();
        worker.wake();
        assertEquals(1, attempts.get());
        unblock.countDown();
        verify(store, timeout(3000).times(2)).prepare(Lane.ONLINE, 15);
        worker.stop();
        verify(drain, times(3)).release();
    }

    @Test void acceptedTaskStaysOnSameThreadWhileShutdownRejectsNewWork() throws Exception {
        start(Lane.ALL, 1, 0);
        var entered = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var claimant = new AtomicReference<Thread>();
        var resolver = new AtomicReference<Thread>();
        var run = new Run(UUID.randomUUID(), UUID.randomUUID(), "assistant", UUID.randomUUID(),
                "queued", Instant.now(), null, List.of(), null);
        var task = new Run.Task(run, "project", "client", "user", null, Instant.now().plusSeconds(30), null);
        when(store.prepare(Lane.ALL, 15)).thenAnswer(call -> {
            claimant.set(Thread.currentThread());
            entered.countDown();
            unblock.await();
            return Optional.of(new RunStore.Preparation(task, Instant.now().plusSeconds(15)));
        });
        when(identities.resolve("project", "client", "user", null)).thenAnswer(call -> {
            resolver.set(Thread.currentThread());
            throw Fault.forbidden();
        });
        worker.wake();
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        Thread.ofVirtual().start(() -> {
            try {
                worker.stop();
                stopped.countDown();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            // The claim is paused until shutdown is waiting for its accepted task.
            await().until(worker::stopping);
        } finally {
            unblock.countDown();
        }
        assertTrue(stopped.await(3, TimeUnit.SECONDS));
        assertSame(claimant.get(), resolver.get());
        worker.poll();
        worker.wake();
        verify(store).prepare(Lane.ALL, 15);
        verify(store).failPreparation(argThat(lease -> lease.task().run().runId().equals(run.runId())),
                argThat(problem -> "ACCESS_DENIED".equals(problem.code())));
        verify(store, never()).start(any());
        verify(drain).release();
    }

    @Test void failureAndRejectedDrainReturnBothPermits() {
        start(Lane.ASSESSMENT, 1, 0);
        when(drain.acquire()).thenReturn(false, true);
        when(store.prepare(Lane.ASSESSMENT, 15)).thenThrow(new IllegalStateException()).thenReturn(Optional.empty());
        worker.wake();
        verifyNoInteractions(store);
        worker.poll();
        await().untilAsserted(() -> verify(drain).acquire());
        awaitFree();
        worker.poll();
        await().untilAsserted(() -> verify(drain).release());
        awaitFree();
        worker.poll();
        await().untilAsserted(() -> verify(drain, times(2)).release());
        awaitFree();
        verify(store, times(2)).prepare(Lane.ASSESSMENT, 15);
    }

    private void awaitFree() {
        await().untilAsserted(() -> {
            for (var budget : List.of("execution", "claim"))
                assertEquals(1.0, meters.get("cw.worker.available")
                        .tags("lane", "ASSESSMENT", "budget", budget).gauge().value());
        });
    }
}
