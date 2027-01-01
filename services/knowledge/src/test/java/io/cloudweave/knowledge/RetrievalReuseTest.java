package io.cloudweave.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;
import io.cloudweave.governance.BillingPort;
import io.cloudweave.identity.*;
import io.cloudweave.knowledge.KnowledgePort.Source;
import io.cloudweave.model.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

class RetrievalReuseTest {
    private static final String QUERY = "circuit";
    private static final List<String> BASES = List.of("line");
    private static final List<Knowledge.Index> INDEX = List.of(new Knowledge.Index("line", "e", "e@1", 1));
    private static final Source ITEM = new Source("1", "SLA", "1", "v1", "circuit", "line", "notice");
    private static final RetrievalProfile PLAN = plan(20);
    private static final Actor READER = reader("notice");

    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final AtomicLong nanos = new AtomicLong();
    private final HotQueries cache = new HotQueries(metrics, 4000, nanos::get);
    private final Knowledge kb = mock(Knowledge.class);
    private final LibraryBudget budget = mock(LibraryBudget.class);
    private final RetrievalPlans plans = mock(RetrievalPlans.class);
    private final CandidateStore candidates = mock(CandidateStore.class);
    private final Reranker ranker = mock(Reranker.class);
    private final Identities identity = mock(Identities.class);
    private final BillingPort ledger = mock(BillingPort.class);
    private final ModelPort client = mock(ModelPort.class);
    private final DocumentHeat heat = mock(DocumentHeat.class);
    private final RetrievalMeter meter = new RetrievalMeter(ledger);
    private final RetrievalEngine engine = engine(kb, candidates, heat, cache);

    private static RetrievalProfile plan(int ttl) {
        return new RetrievalProfile("line", RetrievalProfile.Mode.RERANK, List.of(),
                5, 5, 1, 0.5, 0, true, false, 0, ttl, null);
    }

    private static Actor reader(String document) {
        return new Actor("telco", "grant", "u", false, Set.of(), Set.of("line"),
                MemberProfile.Role.VIEWER, MemberProfile.Channel.KEY, false, 3, null,
                new Rights(Set.of(), Set.of("line/" + document), Set.of()));
    }

    private RetrievalEngine engine(Knowledge knowledge, CandidateStore store,
                                   DocumentHeat recorder, HotQueries queries) {
        return new RetrievalEngine(knowledge, budget, plans, store, ranker, queries,
                identity, meter, recorder);
    }

    private static RetrievalEngine.Page search(RetrievalEngine engine, Actor actor) {
        return engine.search(actor, "line", "plan@1", QUERY, 1, false, ignored -> {}, UUID.randomUUID());
    }

    private ModelDirectoryPort.Target target() {
        return new ModelDirectoryPort.Target(new ModelProfile("test", ModelProfile.Kind.EMBEDDING,
                "local", "e", null, null, false, false), client);
    }

    @BeforeEach
    void fixture() {
        when(plans.resolve(any(), anyString(), eq("line"), eq(1))).thenReturn(PLAN);
        when(kb.indexes(any(), eq(BASES))).thenReturn(INDEX);
        when(kb.model(any(), any())).thenReturn(target());
        when(client.embeddingModel()).thenReturn("e");
        when(client.observed(any())).thenReturn(client);
        when(client.embed(QUERY)).thenReturn(new float[]{1, 0});
        when(candidates.recall(any(), eq(BASES), eq(QUERY), anyString(), any(), eq(true)))
                .thenReturn(List.of(new Ranking.Hit(ITEM, 1, 1)));
        when(ledger.reserve(any(), isNull())).thenAnswer(i -> new BillingPort.Reservation(
                UUID.randomUUID(), i.getArgument(0), null, null, 0, null, false));
        when(ranker.modelKey()).thenReturn("local/rerank");
        when(ranker.rank(anyString(), eq(QUERY), anyList())).thenReturn(
                new Reranker.Result(List.of(new Reranker.Score(0, .9)), 17));
    }

    @Test
    void disabledJoiningPaysForEachSimultaneousCallAndKeepsRegularHits() throws Exception {
        var baseline = engine(kb, candidates, heat, new HotQueries(metrics, 0));
        var both = new CountDownLatch(2);
        when(client.embed(QUERY)).thenAnswer(i -> {
            both.countDown();
            assertTrue(both.await(5, TimeUnit.SECONDS));
            return new float[]{1, 0};
        });
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = threads.submit(() -> search(baseline, READER));
            var second = threads.submit(() -> search(baseline, READER));
            assertFalse(first.get(8, TimeUnit.SECONDS).trace().hot());
            assertFalse(second.get(8, TimeUnit.SECONDS).trace().hot());
            assertTrue(search(baseline, READER).trace().hot());
            verify(client, times(2)).embed(QUERY);
            verify(ranker, times(2)).rank(anyString(), eq(QUERY), anyList());
            verify(ledger, times(4)).settle(any(), anyInt(), anyInt(), anyBoolean(), eq(true), anyLong());
            verify(budget, times(3)).search("telco", BASES, QUERY);
            verify(heat, times(3)).record(READER, List.of(ITEM));
        }
    }

    @Test
    void twoConcurrentRequestsShareOneEmbeddingAndRerankButKeepPerRequestControls() throws Exception {
        var wait = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        metrics.config().onMeterAdded(meter -> {
            if ("wait".equals(meter.getId().getTag("outcome"))) wait.countDown();
        });
        when(client.embed(QUERY)).thenAnswer(i -> {
            entered.countDown();
            assertTrue(wait.await(5, TimeUnit.SECONDS));
            return new float[]{1, 0};
        });
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = threads.submit(() -> search(engine, READER));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var second = search(engine, READER);
            var paid = first.get(5, TimeUnit.SECONDS);
            assertEquals(paid.items(), second.items());
            assertEquals(1, paid.trace().embeddings());
            assertEquals(1, paid.trace().reranks());
            assertTrue(second.trace().hot());
            assertEquals(0, second.trace().embeddings());
            assertEquals(0, second.trace().reranks());
            assertTrue(search(engine, READER).trace().hot());
            verify(ledger, times(2)).settle(any(), anyInt(), anyInt(), anyBoolean(), eq(true), anyLong());
            verify(client).embed(QUERY);
            verify(ranker).rank(anyString(), eq(QUERY), anyList());
            verify(budget, times(3)).search("telco", BASES, QUERY);
            verify(heat, times(3)).record(READER, List.of(ITEM));
            verify(identity, times(8)).fresh(READER);
        }
    }

    @Test
    void serialHitsExpireFromWriteAndAnEvictionOrProfileChangeForcesFreshEvidence() {
        assertFalse(search(engine, READER).trace().hot());
        assertFalse(search(engine, READER).trace().hot());
        nanos.set(TimeUnit.SECONDS.toNanos(19));
        assertTrue(search(engine, READER).trace().hot());
        nanos.set(TimeUnit.SECONDS.toNanos(21));
        assertFalse(search(engine, READER).trace().hot());
        assertFalse(search(engine, READER).trace().hot());
        cache.evict("telco", "line");
        assertFalse(search(engine, READER).trace().hot());
        assertFalse(search(engine, READER).trace().hot());
        when(plans.resolve(READER, "plan@1", "line", 1)).thenReturn(plan(10));
        assertFalse(search(engine, READER).trace().hot());
        verify(client, times(7)).embed(QUERY);
    }

    @Test
    void staleRevisionBetweenHitAndHandoffIsRejectedAndNoHeatRecorded() {
        search(engine, READER);
        search(engine, READER);
        when(kb.indexes(READER, BASES)).thenReturn(INDEX)
                .thenReturn(List.of(new Knowledge.Index("line", "e", "e@1", 2)));
        assertEquals(409, assertThrows(Fault.class, () -> search(engine, READER)).status);
        verify(heat, times(2)).record(READER, List.of(ITEM));
        assertFalse(search(engine, READER).trace().hot());
    }

    @Test
    void zeroTtlAndTransactionsBypassBothRetentionAndJoining() {
        assertThrows(IllegalArgumentException.class, () -> new HotQueries(metrics, -1));
        assertThrows(IllegalArgumentException.class, () -> new HotQueries(metrics, 5001));
        var disabled = engine(kb, candidates, heat, new HotQueries(metrics, 0));
        when(plans.resolve(READER, "plan@1", "line", 1)).thenReturn(plan(0));
        for (int n = 0; n < 3; n++) assertFalse(search(disabled, READER).trace().hot());
        when(plans.resolve(READER, "plan@1", "line", 1)).thenReturn(PLAN);
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            for (int n = 0; n < 3; n++) assertFalse(search(engine, READER).trace().hot());
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
        assertFalse(search(engine, READER).trace().hot());
        assertFalse(search(engine, READER).trace().hot());
        assertTrue(search(engine, READER).trace().hot());
    }

    @Test
    void degradedResultsNeverWarmTheCacheAndFailureDoesNotStrandAnotherOwner() {
        when(ranker.rank(anyString(), eq(QUERY), anyList()))
                .thenThrow(new Fault(503, "RERANK_UNAVAILABLE", "offline"));
        for (int n = 0; n < 3; n++)
            assertEquals(List.of("RRF_ONLY"), search(engine, READER).trace().fallbacks());
        verify(ranker, times(3)).rank(anyString(), eq(QUERY), anyList());
        when(client.embed(QUERY)).thenThrow(new Fault(502, "EMBEDDING_FAILED", "offline"));
        assertThrows(Fault.class, () -> search(engine, READER));
        assertThrows(Fault.class, () -> search(engine, READER));
        assertNull(metrics.find("cw.knowledge.hot").tag("outcome", "wait").counter());
    }

    @Test
    void timeoutDoesNotCancelAnotherQueryAndInterruptionIsPreserved() {
        var hot = new HotQueries(metrics, 5);
        var key = HotQueries.Key.of(READER, INDEX, "line", "plan@1", PLAN, 1, QUERY);
        try (var owner = hot.begin(key)) {
            try (var late = hot.begin(key)) {
                assertNull(late.items());
                assertEquals(1, metrics.get("cw.knowledge.hot").tag("outcome", "timeout").counter().count());
            }
            Thread.currentThread().interrupt();
            try {
                assertThrows(Fault.class, () -> hot.begin(key));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
            owner.success(List.of(ITEM));
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CW_TEST_VECTOR_PORT", matches = "[0-9]{4,5}")
    void realPgvectorKeepsDocumentGrantsSeparateAndRecordsEveryAuthorizedHit() throws Exception {
        String url = "jdbc:postgresql://127.0.0.1:" + System.getenv("CW_TEST_VECTOR_PORT") + "/postgres";
        try (var connection = DriverManager.getConnection(url, "cw_retrieval_test",
                System.getenv("CW_TEST_VECTOR_PASSWORD"))) {
            connection.setAutoCommit(false);
            try {
                var db = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
                db.execute("create extension if not exists vector");
                db.execute("create temporary table cw_kb(project text, kb text, model text, embedding_ref text, revision bigint)");
                db.execute("insert into cw_kb values('telco','line','e','e@1',1)");
                db.execute("""
                        create temporary table cw_chunk(id uuid, project text, kb text, document_key text,
                          title text, locator text, revision bigint, content text, active boolean,
                          embedding vector(2), keywords tsvector)
                        """);
                db.execute("""
                        insert into cw_chunk
                        select gen_random_uuid(),'telco','line',name,'SLA','1',1,name,true,
                            '[1,0]'::vector,to_tsvector('simple','circuit')
                        from (values ('notice'),('private')) as sample(name)
                        """);
                db.execute("create temporary table cw_heat(project text, kb text, enabled boolean)");
                db.execute("insert into cw_heat values('telco','line',true)");
                db.execute("""
                        create temporary table cw_heat_hour(project text,kb text,source uuid,
                            bucket timestamptz,hits int,primary key(project,kb,source,bucket))
                        """);
                var json = new Json(new ObjectMapper());
                var store = new Knowledge((a, r, k) -> target(), null, null, db, null, null, json,
                        identity, cache, budget, meter);
                var linked = engine(store, new CandidateStore(db, json),
                        new DocumentHeat(db, json, null, null, false), cache);
                for (String document : List.of("notice", "private")) {
                    for (int n = 0; n < 3; n++) {
                        var result = search(linked, reader(document));
                        assertEquals(document, result.items().getFirst().excerpt());
                        assertEquals(n == 2, result.trace().hot());
                    }
                }
                verify(client, times(4)).embed(QUERY);
                verify(ranker, times(4)).rank(anyString(), eq(QUERY), anyList());
                verify(budget, times(6)).search("telco", BASES, QUERY);
                assertEquals(6, db.queryForObject("select sum(hits) from cw_heat_hour", Integer.class));
            } finally {
                connection.rollback();
            }
        }
    }
}
