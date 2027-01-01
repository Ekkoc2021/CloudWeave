package io.cloudweave.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.catalog.CatalogPort;
import io.cloudweave.cluster.NodeRoles;
import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;
import io.cloudweave.governance.ProjectRulesPort;
import io.cloudweave.governance.Quota;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.Identities;
import io.cloudweave.production.Drain;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Two Runtime workers share only a temporary schema on a disposable loopback PostgreSQL. */
@EnabledIfEnvironmentVariable(named = "CW_WORKER_TEST_PORT", matches = "[1-9][0-9]{3,4}")
class WorkerPostgresTest {
    private final String schema = "worker_" + UUID.randomUUID().toString().replace("-", "");
    private final String url = "jdbc:postgresql://127.0.0.1:" + System.getenv("CW_WORKER_TEST_PORT") + "/postgres";
    private final UUID id = UUID.randomUUID();
    private final GraphRunner graph = mock(GraphRunner.class);
    private final Actor actor = new Actor("demo", "app", "operator", false, Set.of("line"), Set.of());
    private JdbcTemplate db;
    private RunStore store;

    @BeforeEach void prepare() {
        var source = new DriverManagerDataSource(url + "?currentSchema=" + schema,
                "cw_test_126", System.getenv("CW_WORKER_TEST_PASS"));
        db = new JdbcTemplate(source);
        db.execute("create schema " + schema);
        db.execute("""
                create function cw_flow_active(uuid) returns boolean language sql as 'select false';
                create table cw_run(
                    id uuid primary key, project text default 'demo', client text default 'app',
                    actor text default 'operator', agent_key text default 'line', release_id uuid default gen_random_uuid(),
                    conversation_id uuid default gen_random_uuid(), idem_key text default 'line-126',
                    request jsonb default '{"message":"线路状态"}', status text default 'queued',
                    created_at timestamptz default clock_timestamp(), started_at timestamptz, progress_at timestamptz,
                    due_at timestamptz default clock_timestamp()+interval '90 seconds', finished_at timestamptz,
                    flow_id uuid, auth_until timestamptz, idle_seconds integer default 0,
                    assessment boolean default false, assessment_claimed boolean default false,
                    answer text, citations jsonb default '[]', error jsonb, seq integer default 0,
                    worker_metrics jsonb, learning_path text, memory_eligible boolean);
                create table cw_event(run_id uuid, seq int, kind text, data jsonb, primary key(run_id,seq))
                """);
        db.update("insert into cw_run(id) values(?)", id);
        var raw = new RunStore(db, new Json(new ObjectMapper()), null, null, null, null, null, null,
                null, new RunSignals(source, false, 8), null);
        var proxy = new ProxyFactory(raw);
        proxy.setProxyTargetClass(true);
        var tx = new TransactionInterceptor();
        tx.setTransactionManager(new DataSourceTransactionManager(source));
        tx.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        proxy.addAdvice(tx);
        store = (RunStore) proxy.getProxy();
    }

    @AfterEach void discard() {
        if (db != null) db.execute("drop schema if exists " + schema + " cascade");
    }

    private Worker node() {
        var identities = mock(Identities.class);
        when(identities.resolve("demo", "app", "operator", null)).thenReturn(actor);
        return node(identities);
    }

    private Worker node(Identities identities) {
        var nodes = new NodeRoles(new MockEnvironment().withProperty("cw.node.roles", "run"));
        var catalog = mock(CatalogPort.class);
        when(catalog.version(eq(actor), eq("line"), any())).thenReturn(
                new CatalogPort.Published(UUID.randomUUID(), mock(AgentSpec.class)));
        var rules = mock(ProjectRulesPort.class);
        when(rules.current("demo")).thenReturn(new ProjectRulesPort.Version(1, Quota.defaults()));
        var drain = mock(Drain.class);
        when(drain.accepting()).thenReturn(true);
        when(drain.acquire()).thenReturn(true);
        return new Worker(nodes, graph, null, identities, store, drain, catalog, rules,
                1, 0, 1, 15, 15, true, true, false);
    }

    @Test void twoWorkersExecuteOneCommittedJobAndWriteOneEventChain() throws Exception {
        doAnswer(call -> {
            Execution execution = call.getArgument(0);
            execution.step("generation");
            execution.answer = "专线工单已受理";
            return null;
        }).when(graph).run(any());
        var first = node();
        var second = node();
        try {
            first.poll();
            second.poll();
            await().atMost(8, TimeUnit.SECONDS).untilAsserted(() ->
                    assertEquals("completed", db.queryForObject("select status from cw_run", String.class)));
        } finally {
            first.stop();
            second.stop();
        }
        verify(graph).run(any());
        assertEquals("run.started,step.started,run.completed",
                db.queryForObject("select string_agg(kind,',' order by seq) from cw_event", String.class));
    }

    @Test void expiredReadOnlyClaimCanBeTakenOverButAStartedRunCannot() {
        var first = store.prepare(NodeRoles.Lane.ALL, 1).orElseThrow();
        assertEquals("queued", first.task().run().status());
        assertEquals(0, db.queryForObject("select count(*) from cw_event", Integer.class));
        // Wait for the database's clock. No JVM clock or test sleeps define expiry.
        await().atMost(6, TimeUnit.SECONDS).until(() ->
                db.queryForObject("select progress_at<=clock_timestamp() from cw_run", Boolean.class));
        assertFalse(store.start(first));
        var replacement = store.prepare(NodeRoles.Lane.ONLINE, 15).orElseThrow();
        assertTrue(replacement.until().isAfter(first.until()));
        assertTrue(store.claim().isEmpty());
        store.failPreparation(first, Fault.forbidden().problem());
        assertFalse(store.start(first));
        assertTrue(store.start(replacement));
        assertFalse(store.start(replacement));
        store.failPreparation(first, Fault.forbidden().problem());
        assertTrue(store.prepare(NodeRoles.Lane.ALL, 1).isEmpty());
        assertEquals("running", db.queryForObject("select status from cw_run", String.class));
        assertEquals(1, db.queryForObject("select count(*) from cw_event", Integer.class));
    }

    @Test void executionFenceAndFirstEventRollbackTogether() {
        var pending = store.prepare(NodeRoles.Lane.ALL, 15).orElseThrow();
        db.execute("alter table cw_event add constraint reject_start check (kind <> 'run.started')");
        assertThrows(DataIntegrityViolationException.class, () -> store.start(pending));
        assertEquals("queued", db.queryForObject("select status from cw_run", String.class));
        assertEquals(0, db.queryForObject("select seq from cw_run", Integer.class));
        db.execute("alter table cw_event drop constraint reject_start");
        assertTrue(store.start(pending));
    }

    @ParameterizedTest
    @ValueSource(strings = {"status='cancelled'", "due_at=clock_timestamp()", "flow_id=gen_random_uuid()"})
    void cancellationExpiryAndWorkflowStopFenceThePreparedWorker(String mutation) {
        var pending = store.prepare(NodeRoles.Lane.ALL, 15).orElseThrow();
        db.execute("update cw_run set " + mutation);
        assertFalse(store.start(pending));
        store.failPreparation(pending, Fault.forbidden().problem());
        assertEquals(0, db.queryForObject("select count(*) from cw_event", Integer.class));
    }

    @Test void legacyClaimHonorsAssessmentPartitionAndPreservesRunningContract() {
        db.update("update cw_run set assessment=true, idem_key='ev:1'");
        assertTrue(store.claim(NodeRoles.Lane.ONLINE).isEmpty());
        var task = store.claim(NodeRoles.Lane.ASSESSMENT).orElseThrow();
        assertTrue(task.evaluation());
        assertEquals("running", task.run().status());
        assertTrue(db.queryForObject("select assessment_claimed from cw_run", Boolean.class));
    }

    @Test void validRejectionFinishesQueuedRunWithoutExternalInvocation() {
        var pending = store.prepare(NodeRoles.Lane.ALL, 15).orElseThrow();
        store.failPreparation(pending, Fault.forbidden().problem());
        assertEquals("ACCESS_DENIED", db.queryForObject("select error->>'code' from cw_run", String.class));
        assertEquals("run.failed", db.queryForObject("select kind from cw_event", String.class));
        assertFalse(store.start(pending));
        verifyNoInteractions(graph);
    }

    @Test void resumedOldWorkerDoesNotInvokeGraphAgainAfterTakeover() throws Exception {
        var paused = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var slowIdentity = mock(Identities.class);
        when(slowIdentity.resolve("demo", "app", "operator", null)).thenAnswer(call -> {
            paused.countDown();
            release.await();
            return actor;
        });
        doAnswer(call -> {
            Execution e = call.getArgument(0);
            e.answer = "正常完成";
            return null;
        }).when(graph).run(any());
        var first = node(slowIdentity);
        var replacement = node();
        try {
            first.wake();
            assertTrue(paused.await(5, TimeUnit.SECONDS));
            // Simulate expiry while the first worker is stalled at identity lookup.
            db.update("update cw_run set progress_at=clock_timestamp()-interval '1 second'");
            replacement.wake();
            await().untilAsserted(() ->
                    assertEquals("completed", db.queryForObject("select status from cw_run", String.class)));
        } finally {
            release.countDown();
            first.stop();
            replacement.stop();
        }
        verify(graph).run(any());
        assertEquals("run.started,run.completed",
                db.queryForObject("select string_agg(kind,',' order by seq) from cw_event", String.class));
    }
}
