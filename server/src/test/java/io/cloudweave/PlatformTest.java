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
    @Autowired RunStore store;
    @Autowired ContextProvider memory;
    @Autowired MockMvc mvc;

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
