package io.cloudweave;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import io.cloudweave.catalog.*;
import io.cloudweave.common.Fault;
import io.cloudweave.context.ContextProvider;
import io.cloudweave.identity.*;
import io.cloudweave.runtime.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.util.*;
import java.util.concurrent.*;

@SpringBootTest(
        properties = {
            "cw.worker-enabled=false",
            "cw.model.chat-key=integration-test-only",
            "cw.model.chat-name=deepseek-v4-flash",
            "cw.clients[0].project=testa",
            "cw.clients[0].client=test",
            "cw.clients[0].user=user",
            "cw.clients[0].token=test-placeholder-for-integration-00001",
            "cw.clients[0].admin=true",
            "cw.clients[1].project=testb",
            "cw.clients[1].client=test",
            "cw.clients[1].user=user",
            "cw.clients[1].token=test-placeholder-for-integration-00002",
            "cw.clients[1].admin=true"
        })
@EnabledIfEnvironmentVariable(named = "CW_DB_TEST", matches = "true")
@AutoConfigureMockMvc
class PlatformTest {
    @Autowired io.cloudweave.registry.Registry resources;
    @Autowired io.cloudweave.model.ModelDirectory directory;

    @Test
    void modelRevisionsCannotDriftOrCrossProjects() {
        var a = access.resolve("testa", "test", "user");
        var b = access.resolve("testb", "test", "user");
        var first =
                new io.cloudweave.model.ModelProfile(
                        "一",
                        io.cloudweave.model.ModelProfile.Kind.CHAT,
                        "chat",
                        "deepseek-v4-flash",
                        0.2,
                        1024,
                        true,
                        true);
        var second =
                new io.cloudweave.model.ModelProfile(
                        "二", first.kind(), "chat", first.model(), 0.7, 2048, false, false);
        var kind = io.cloudweave.registry.Registry.Kind.MODEL;
        var type = io.cloudweave.model.ModelProfile.class;
        resources.save(
                a, kind, key, new io.cloudweave.registry.Registry.Change<>(0, true, first), type);
        assertThatThrownBy(
                        () ->
                                resources.save(
                                        a,
                                        kind,
                                        key,
                                        new io.cloudweave.registry.Registry.Change<>(
                                                0, true, first),
                                        type))
                .isInstanceOf(Fault.class);
        resources.save(
                a, kind, key, new io.cloudweave.registry.Registry.Change<>(1, true, second), type);
        assertThat(resources.resolve(a, kind, key + "@1", type)).isEqualTo(first);
        assertThatThrownBy(() -> resources.resolve(b, kind, key + "@1", type))
                .isInstanceOf(Fault.class);
        assertThatThrownBy(
                        () ->
                                directory.target(
                                        a,
                                        key + "@1",
                                        io.cloudweave.model.ModelProfile.Kind.EMBEDDING))
                .isInstanceOf(Fault.class);
        resources.save(
                a, kind, key, new io.cloudweave.registry.Registry.Change<>(2, false, second), type);
        assertThatThrownBy(() -> resources.resolve(a, kind, key + "@1", type))
                .isInstanceOf(Fault.class)
                .hasMessageContaining("停用");
    }

    @Test
    void modelCenterRejectsForeignEndpointsAndNonAdmins() throws Exception {
        var actor = new Actor("testa", "web", "viewer", false, Set.of(), Set.of());
        assertThatThrownBy(() -> directory.visible(actor)).isInstanceOf(Fault.class);
        var profile =
                new io.cloudweave.model.ModelProfile(
                        "model",
                        io.cloudweave.model.ModelProfile.Kind.CHAT,
                        "bad",
                        "name",
                        0.0,
                        256,
                        true,
                        true);
        assertThatThrownBy(
                        () -> directory.validate(access.resolve("testa", "test", "user"), profile))
                .isInstanceOf(Fault.class);
        mvc.perform(
                        get("/admin/models/providers")
                                .header(
                                        "Authorization",
                                        "Bearer test-placeholder-for-integration-00001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].key").doesNotExist())
                .andExpect(jsonPath("$[0].url").doesNotExist());
    }

    @Autowired io.cloudweave.governance.Ledger ledger;
    @Autowired io.cloudweave.governance.Operations operations;

    @Test
    void usageSettlementIsIdempotent() throws Exception {
        String project = "test" + UUID.randomUUID().toString().substring(0, 8);
        db.update(
                "insert into cw_resource(project,kind,resource_key,revision,enabled)"
                        + " values(?,'QUOTA','project',1,true)",
                project);
        var q =
                new io.cloudweave.governance.Quota(
                        5,
                        50,
                        2,
                        100,
                        2,
                        true,
                        5,
                        3,
                        2,
                        1,
                        0,
                        0,
                        80,
                        2000,
                        Map.of("svc/test", new io.cloudweave.governance.Quota.Rate(1000, 2000)));
        db.update(
                "insert into"
                    + " cw_resource_version(project,kind,resource_key,revision,config,created_by)"
                    + " values(?,'QUOTA','project',1,?::jsonb,'test')",
                project,
                new io.cloudweave.common.Json(new com.fasterxml.jackson.databind.ObjectMapper())
                        .write(q));
        var request =
                new io.cloudweave.governance.Ledger.Request(
                        project, null, "CHAT", "svc/test", 20, 80);
        var start = new CountDownLatch(1);
        var issued = new ArrayList<Future<io.cloudweave.governance.Ledger.Reservation>>();
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 8; i++)
                issued.add(
                        exec.submit(
                                () -> {
                                    start.await();
                                    return ledger.reserve(request, null);
                                }));
            start.countDown();
        }
        var accepted = new ArrayList<io.cloudweave.governance.Ledger.Reservation>();
        for (var f : issued) {
            var r = f.get();
            if (r.denial() == null) accepted.add(r);
            else assertThat(r.denial()).isEqualTo("TPM_LIMIT");
        }
        assertThat(accepted).hasSize(1);
        var ticket = accepted.getFirst();
        assertThat(ticket.denial()).isNull();
        assertThat(ledger.reserve(request, null).denial()).isEqualTo("TPM_LIMIT");
        ledger.settle(ticket, 2, 5, true, true, 2);
        ledger.settle(ticket, 9, 90, true, true, 18);
        var day = operations.statement(project, ticket.day());
        assertThat(day.get("ledgerNano")).isEqualTo(12000L);
        assertThat(day.get("differenceNano")).isEqualTo(0L);
    }

    @Autowired RunStore store;
    @Autowired io.cloudweave.resilience.CircuitBreaker breaker;

    @Test
    void singleProbeAcrossConcurrentCallersAndLateSuccessDoesNotHeal() throws Exception {
        var k = new io.cloudweave.resilience.CircuitBreaker.Key("testa", key, "provider", "a");
        var p =
                new io.cloudweave.resilience.ResiliencePolicy(
                        "test",
                        1,
                        20,
                        100,
                        1,
                        1,
                        Set.of(io.cloudweave.resilience.ResiliencePolicy.Failure.SERVER),
                        List.of(),
                        false);
        var stale = breaker.acquire(k).orElseThrow();
        breaker.finish(breaker.acquire(k).orElseThrow(), true, p);
        breaker.finish(stale, false, p);
        assertThat(breaker.acquire(k)).isEmpty();
        assertThat(
                        breaker.acquire(
                                new io.cloudweave.resilience.CircuitBreaker.Key(
                                        "testb", key, "provider", "a")))
                .isPresent();
        db.update(
                "update cw_breaker set open_until=clock_timestamp() where project='testa' and"
                        + " policy_ref=?",
                key);
        try (var pool = Executors.newFixedThreadPool(6)) {
            var futures =
                    java.util.stream.IntStream.range(0, 6)
                            .mapToObj(i -> pool.submit(() -> breaker.acquire(k)))
                            .toList();
            var permits = new ArrayList<io.cloudweave.resilience.CircuitBreaker.Permit>();
            for (var future : futures) future.get(10, TimeUnit.SECONDS).ifPresent(permits::add);
            assertThat(permits).hasSize(1);
            assertThat(permits.getFirst().probe()).isTrue();
            // An interrupted recovery probe must let the next caller retry immediately.
            breaker.abandon(permits.getFirst());
            var secondProbe = breaker.acquire(k).orElseThrow();
            assertThat(secondProbe.probe()).isTrue();
            breaker.finish(permits.getFirst(), false, p);
            assertThat(breaker.acquire(k)).isEmpty();
            breaker.finish(secondProbe, false, p);
            assertThat(breaker.acquire(k).orElseThrow().probe()).isFalse();
        }
    }

    @Autowired ContextProvider memory;
    @Autowired MockMvc mvc;
    @Autowired org.springframework.jdbc.core.JdbcTemplate db;

    @Test
    @org.springframework.transaction.annotation.Transactional
    void elapsedSessionDeniesNewTurnButNotOriginalIdempotencyKey() {
        var a = setupAgent();
        var payload = new Run.Input("start", null, null);
        var first = store.create(a, key, "session-first", payload);
        store.cancel(a, first.runId());
        var q =
                new io.cloudweave.governance.Quota(
                        100, 5000, 12, 5000000, 0, false, 10, 30, 0, 1, 0, 0, 80, 10000, Map.of());
        resources.save(
                a,
                io.cloudweave.registry.Registry.Kind.QUOTA,
                "project",
                new io.cloudweave.registry.Registry.Change<>(0, true, q),
                io.cloudweave.governance.Quota.class);
        db.update(
                "update cw_run set finished_at=clock_timestamp()-interval '61 seconds' where id=?",
                first.runId());
        assertThat(store.create(a, key, "session-first", payload).runId()).isEqualTo(first.runId());
        assertThatThrownBy(
                        () ->
                                store.create(
                                        a,
                                        key,
                                        "session-second",
                                        new Run.Input("next", first.conversationId(), null)))
                .isInstanceOfSatisfying(
                        Fault.class, f -> assertThat(f.code).isEqualTo("SESSION_EXPIRED"));
    }

    @Test
    void deadlineWinsOverLateProviderError() {
        var a = setupAgent();
        var run = store.create(a, key, "timeout-1", new Run.Input("deadline", null, null));
        db.update(
                "update cw_run set due_at=clock_timestamp()-interval '1 second' where id=?",
                run.runId());
        assertThat(store.expired()).contains(run.runId());
        store.fail(run.runId(), new Fault(502, "EXECUTION_FAILED", "provider").problem());
        store.fail(run.runId(), new Fault(502, "EXECUTION_FAILED", "late").problem());
        assertThat(store.require(a, run.runId()).error().code()).isEqualTo("TIMEOUT");
        assertThat(operations.trace(a.project(), run.runId()))
                .containsKeys("steps", "usage", "attempts");
        assertThat(operations.overview(a.project(), 5)).containsKeys("traffic", "alerts", "runs");
        assertThat(store.events(run.runId(), 0))
                .extracting(Run.Event::kind)
                .containsExactly("run.failed");
    }

    @Test
    void eventStreamRejectsCrossProjectBeforeSendingBytes() throws Exception {
        var a = setupAgent();
        var run = store.create(a, key, "sse-test", new Run.Input("hello", null, null));
        try {
            mvc.perform(
                            get("/v1/runs/{id}/events", run.runId())
                                    .accept("text/event-stream")
                                    .header(
                                            "Authorization",
                                            "Bearer test-placeholder-for-integration-00002"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        } finally {
            store.cancel(a, run.runId());
        }
    }

    @Test
    void paginationFiltersBeforeLimit() {
        var a = setupAgent();
        for (String suffix : List.of(".b", "-a", "_c")) {
            catalog.save(a, key + suffix, 0, catalog.draft(a, key).spec());
            catalog.publish(a, key + suffix, 1);
        }
        var staff =
                new Actor(
                        a.project(),
                        "viewer",
                        "staff",
                        false,
                        Set.of(key + "-a", key + ".b", key + "_c"),
                        Set.of());
        var page = catalog.visible(staff, "", 2);
        assertThat(page)
                .extracting(Catalog.Entry::agentKey)
                .containsExactly(key + "-a", key + ".b");
        assertThat(catalog.visible(staff, page.getLast().agentKey(), 2))
                .extracting(Catalog.Entry::agentKey)
                .containsExactly(key + "_c");
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void legacyWorkerCannotDispatchAssessment() {
        var a = setupAgent();
        var release = catalog.version(a, key, null).id();
        var run = store.assess(a, key, release, UUID.randomUUID(), "{}");
        assertThatThrownBy(
                        () ->
                                db.update(
                                        "update cw_run set status='running' where id=?",
                                        run.runId()))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class)
                .hasMessageContaining("cw_assessment_worker");
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void legacyApprovalIsNotPublicationAuthority() {
        var a = setupAgent();
        var release = catalog.version(a, key, null).id();
        assertThatThrownBy(
                        () ->
                                db.update(
                                        """
insert into cw_skill_review(project,release_id,path,state,reviewer,reviewed_skill,samples,published_ref)
values(?,?,'current_date','PUBLISHED','legacy','{}'::jsonb,5,'legacy@1')
""",
                                        a.project(),
                                        release))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class)
                .hasMessageContaining("cw_publish_with_exam");
    }

    private Actor setupAgent() {
        var a = access.resolve("testa", "test", "user");
        catalog.save(
                a,
                key,
                0,
                new AgentSpec(
                        "Test",
                        "",
                        "test",
                        AgentSpec.Mode.CHAT,
                        null,
                        3,
                        2,
                        45,
                        List.of(),
                        "",
                        List.of("order")));
        catalog.publish(a, key, 1);
        return a;
    }

    @Test
    void cancellationIsTerminalAndNotifiesOnce() {
        var a = setupAgent();
        var payload = new Run.Input("Q", null, null);
        var id = store.create(a, key, "request-1", payload).runId();
        assertThat(store.create(a, key, "request-1", payload).runId()).isEqualTo(id);
        assertThatThrownBy(
                        () -> store.create(a, key, "request-1", new Run.Input("other", null, null)))
                .isInstanceOf(Fault.class);
        assertThatThrownBy(() -> store.require(access.resolve("testb", "test", "user"), id))
                .isInstanceOf(Fault.class);
        store.cancel(a, id);
        store.complete(id, "late", List.of());
        assertThat(store.cancel(a, id).status()).isEqualTo("cancelled");
        assertThat(store.events(id, 0))
                .extracting(Run.Event::kind)
                .containsExactly("run.cancelled");
    }

    @Test
    void purgeDoesNotRaceAnActiveLaneOrLeaveEventPayloads() throws Exception {
        var a = setupAgent();
        var run = store.create(a, key, "erase-test", new Run.Input("sensitive", null, null));
        var uri =
                "/v1/conversations/"
                        + run.conversationId()
                        + "/memory?releaseId="
                        + run.releaseId();
        String auth = "Bearer test-placeholder-for-integration-00001";
        mvc.perform(delete(uri).header("Authorization", auth)).andExpect(status().isConflict());
        store.cancel(a, run.runId());
        mvc.perform(delete(uri).header("Authorization", auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.erased").value(1));
        assertThat(store.events(run.runId(), 0)).isEmpty();
        assertThat(
                        db.queryForObject(
                                "select request='{}'::jsonb and answer is null and error is null"
                                        + " and forgotten_at is not null from cw_run where id=?",
                                Boolean.class,
                                run.runId()))
                .isTrue();
    }

    @Test
    void oneLaneAndScopedHistory() {
        var a = setupAgent();
        var run = store.create(a, key, "request-1", new Run.Input("hello", null, null));
        assertThatThrownBy(
                        () ->
                                store.create(
                                        a,
                                        key,
                                        "request-2",
                                        new Run.Input("Q", run.conversationId(), null)))
                .isInstanceOf(Fault.class);
        var task = store.claim().orElseThrow();
        assertThat(task.run().runId()).isEqualTo(run.runId());
        store.emit(run.runId(), "answer.delta", Map.of("text", "hi"));
        store.complete(run.runId(), "hi", List.of());
        assertThat(store.events(run.runId(), 1))
                .extracting(Run.Event::kind)
                .containsExactly("answer.delta", "run.completed");
        var scope = new ContextProvider.Scope(a, key, run.conversationId(), run.releaseId());
        assertThat(memory.recall(scope, 2, 10))
                .containsExactly(new ContextProvider.Turn("hello", "hi"));
        assertThat(memory.recall(scope, 2, 6)).isEmpty();
        assertThat(
                        memory.recall(
                                new ContextProvider.Scope(
                                        a, key, run.conversationId(), UUID.randomUUID()),
                                2,
                                100))
                .isEmpty();
        var b = access.resolve("testb", "test", "user");
        assertThat(
                        memory.recall(
                                new ContextProvider.Scope(
                                        b, key, run.conversationId(), run.releaseId()),
                                2,
                                100))
                .isEmpty();
    }

    @Test
    void concurrentRetriesOnlyAdmitOne() throws Exception {
        var a = setupAgent();
        var input = new Run.Input("retry", null, Map.of("order", "A"));
        try (var pool = Executors.newFixedThreadPool(5)) {
            var tasks =
                    java.util.stream.IntStream.range(0, 8)
                            .mapToObj(
                                    i ->
                                            pool.submit(
                                                    () ->
                                                            store.create(
                                                                            a,
                                                                            key,
                                                                            "retry-1234",
                                                                            input)
                                                                    .runId()))
                            .toList();
            var ids = new HashSet<UUID>();
            for (var f : tasks) ids.add(f.get(15, TimeUnit.SECONDS));
            assertThat(ids).hasSize(1);
            store.cancel(a, ids.iterator().next());
        }
    }

    @Autowired Access access;
    @Autowired Catalog catalog;
    private final String key = "app-" + UUID.randomUUID();

    @Test
    void refusesUndeclaredInputs() {
        var a = setupAgent();
        assertThatThrownBy(
                        () ->
                                store.create(
                                        a,
                                        key,
                                        "request-1",
                                        new Run.Input("Q", null, Map.of("project", "b"))))
                .isInstanceOf(Fault.class)
                .hasMessageContaining("未声明");
    }

    @Test
    void security() throws Exception {
        mvc.perform(get("/v1/me")).andExpect(status().isUnauthorized());
        mvc.perform(get("/v1/me").header("Authorization", "Bearer wrong"))
                .andExpect(status().isUnauthorized());
        mvc.perform(
                        get("/v1/me")
                                .header(
                                        "Authorization",
                                        "Bearer test-placeholder-for-integration-00001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.project").value("testa"));
    }

    @Test
    void revisionsAreIsolated() {
        var a = access.resolve("testa", "test", "user");
        var b = access.resolve("testb", "test", "user");
        var first =
                new AgentSpec(
                        "v1",
                        "test",
                        "prompt",
                        AgentSpec.Mode.CHAT,
                        null,
                        3,
                        2,
                        45,
                        List.of(),
                        "",
                        List.of("order"));
        catalog.save(a, key, 0, first);
        assertThatThrownBy(() -> catalog.version(a, key, null)).isInstanceOf(Fault.class);
        var published = catalog.publish(a, key, 1);
        assertThat(catalog.publish(a, key, 1)).isEqualTo(published);
        assertThatThrownBy(() -> catalog.save(a, key, 0, first)).isInstanceOf(Fault.class);
        assertThatThrownBy(() -> catalog.draft(b, key)).isInstanceOf(Fault.class);
        var second =
                new AgentSpec(
                        "v2",
                        "test",
                        "prompt",
                        AgentSpec.Mode.CHAT,
                        null,
                        3,
                        2,
                        45,
                        List.of(),
                        "",
                        List.of("order"));
        catalog.save(a, key, 1, second);
        assertThat(catalog.version(a, key, null).spec().name()).isEqualTo("v1");
        catalog.publish(a, key, 2);
        assertThat(catalog.version(a, key, null).spec().name()).isEqualTo("v2");
        catalog.rollback(a, key, published.id());
        assertThat(catalog.version(a, key, null).spec()).isEqualTo(first);
        assertThat(catalog.history(a, key)).hasSize(2);
    }
}
