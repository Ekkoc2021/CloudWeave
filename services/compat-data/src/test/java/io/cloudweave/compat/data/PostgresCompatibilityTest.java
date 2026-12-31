package io.cloudweave.compat.data;

import static org.junit.jupiter.api.Assertions.*;

import com.zaxxer.hikari.HikariDataSource;
import io.cloudweave.compat.data.DocumentMapper.Document;
import io.cloudweave.compat.data.DocumentMapper.Scope;
import org.apache.ibatis.session.LocalCacheScope;
import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@EnabledIfEnvironmentVariable(named = "CW_COMPAT_DB_URL", matches = "jdbc:postgresql://.+")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresCompatibilityTest {
    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApplication {}

    private static final String SCHEMA = "cw_compat_" + UUID.randomUUID().toString().replace("-", "");
    private static final Scope SCOPE =
            new Scope("telco", "east", "[\"policy\"]", "[\"policy/gold\"]");

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> System.getenv("CW_COMPAT_DB_URL"));
        properties.add("spring.datasource.username", () -> System.getenv("CW_COMPAT_DB_USER"));
        properties.add("spring.datasource.password", () -> System.getenv("CW_COMPAT_DB_PASSWORD"));
        properties.add("spring.datasource.hikari.schema", () -> SCHEMA);
        properties.add("spring.flyway.default-schema", () -> SCHEMA);
        properties.add("spring.flyway.schemas", () -> SCHEMA);
    }

    @Autowired HikariDataSource pool;
    @Autowired Flyway flyway;
    @Autowired SqlSessionFactory sessions;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate sql;
    @Autowired OutboxMapper outbox;
    @Autowired DocumentMapper documents;

    @BeforeEach
    void emptyFixtures() {
        assertEquals(SCHEMA, sql.queryForObject("select current_schema()", String.class));
        sql.update("delete from cw_job_outbox");
        sql.update("delete from probe_document");
    }

    @AfterAll
    void removeGeneratedSchema() {
        if (sql != null) sql.execute("drop schema " + SCHEMA + " cascade");
    }

    @Test
    void poolMigrationsAndMapperShareOneDataSource() {
        var config = sessions.getConfiguration();
        assertSame(pool, config.getEnvironment().getDataSource());
        assertTrue(pool.isAutoCommit());
        assertFalse(config.isCacheEnabled());
        assertEquals(LocalCacheScope.STATEMENT, config.getLocalCacheScope());
        assertEquals("1", flyway.info().current().getVersion().getVersion());
        assertEquals(0, flyway.migrate().migrationsExecuted);
    }

    private static Document sample(String tenant, String project, String key, boolean active) {
        boolean allowed = active && key.equals("gold") && tenant.equals("telco") && project.equals("east");
        String title = allowed ? "SLA" : "SLA SLA SLA";
        return new Document(UUID.randomUUID(), tenant, project, "policy", key, active, title);
    }

    private UUID seedCandidates() {
        var allowed = sample("telco", "east", "gold", true);
        for (var row : List.of(
                sample("other", "east", "gold", true),
                sample("telco", "west", "gold", true),
                sample("telco", "east", "disabled", true),
                sample("telco", "east", "gold", false),
                allowed)) {
            assertEquals(1, documents.insert(row));
        }
        return allowed.id();
    }

    @Test
    void scopePrecedesLexicalLimitAndEmptyRightsDeny() {
        UUID id = seedCandidates();
        assertEquals(List.of(id), documents.lexical(SCOPE, "sla", 1));
        var denied = new Scope("telco", "east", "[\"policy\"]", "[]");
        assertTrue(documents.lexical(denied, "sla", 10).isEmpty());
        var noBase = new Scope("telco", "east", "[]", "[\"policy/gold\"]");
        assertTrue(documents.lexical(noBase, "sla", 10).isEmpty());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CW_COMPAT_VECTOR", matches = "true")
    void scopePrecedesVectorLimitEvenWhenOtherTenantsMatchExactly() {
        var id = seedCandidates();
        var exact = "[1,0" + ",0".repeat(1022) + "]";
        var weaker = "[1,1" + ",0".repeat(1022) + "]";
        sql.execute("create table probe_embedding (id uuid primary key, embedding public.vector(1024))");
        sql.update("""
                insert into probe_embedding
                select id, (case when id = ? then ? else ? end)::public.vector from probe_document
                """, id, weaker, exact);
        assertEquals(List.of(id), documents.vector(SCOPE, exact, 1));
        assertTrue(documents.vector(new Scope("telco", "east", "[]", "[]"), exact, 5).isEmpty());
    }

    @Test
    void orphanOutboxWritesAreRejected() {
        assertThrows(IllegalTransactionStateException.class,
                () -> outbox.append(UUID.randomUUID(), "INGEST"));
        assertTrue(outbox.claim(UUID.randomUUID(), 2).isEmpty());
    }

    @Test
    void rejectedOutboxWriteRollsBackBaseMapperInsert() {
        var row = sample("telco", "east", "gold", true);
        assertThrows(DataIntegrityViolationException.class, () -> tx.executeWithoutResult(status -> {
            assertEquals(1, documents.insert(row));
            assertEquals(List.of(row.id()), documents.lexical(SCOPE, "sla", 1));
            outbox.append(row.id(), "INVALID");
        }));
        assertTrue(documents.lexical(SCOPE, "sla", 1).isEmpty());
        assertTrue(outbox.claim(UUID.randomUUID(), 2).isEmpty());
    }

    @Test
    void returningUpdateIsRolledBackAndNotReplayedFromCache() {
        UUID id = UUID.randomUUID();
        tx.executeWithoutResult(status -> outbox.append(id, "INGEST"));
        UUID lease = UUID.randomUUID();
        tx.executeWithoutResult(status -> {
            var delivery = outbox.claim(lease, 2).orElseThrow();
            assertEquals(new OutboxMapper.Delivery(id, "INGEST", lease, 1), delivery);
            assertTrue(outbox.claim(lease, 2).isEmpty());
            status.setRollbackOnly();
        });
        assertEquals(1, outbox.claim(UUID.randomUUID(), 2).orElseThrow().attempts());
    }

    @Test
    @Timeout(15)
    void secondConnectionSkipsLockedHeadAndCannotReclaimIt() {
        UUID head = UUID.randomUUID(), next = UUID.randomUUID();
        tx.executeWithoutResult(status -> {
            outbox.append(head, "INGEST");
            outbox.append(next, "EVAL");
        });
        sql.update("update cw_job_outbox set next_at=now()-interval '1 minute' where id=?", head);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            tx.executeWithoutResult(status -> {
                assertEquals(head, outbox.claim(UUID.randomUUID(), 2).orElseThrow().id());
                // Keep this transaction open so a missing SKIP LOCKED cannot pass accidentally.
                var worker = executor.submit(() -> outbox.claim(UUID.randomUUID(), 2).orElseThrow());
                var delivery = assertDoesNotThrow(() -> worker.get(4, TimeUnit.SECONDS));
                assertEquals(next, delivery.id());
            });
        }
        assertTrue(outbox.claim(UUID.randomUUID(), 2).isEmpty());
    }

    @Test
    void staleAckAndDuplicateDeliveryCannotWin() {
        var row = sample("telco", "east", "gold", true);
        tx.executeWithoutResult(status -> {
            documents.insert(row);
            outbox.append(row.id(), "INGEST");
        });
        var first = outbox.claim(UUID.randomUUID(), 2).orElseThrow();
        sql.update("update cw_job_outbox set next_at=now()-interval '1 minute' where id=?", row.id());
        var retry = outbox.claim(UUID.randomUUID(), 2).orElseThrow();
        assertEquals(2, retry.attempts());
        assertEquals(0, outbox.sent(first.id(), first.lease()));
        assertEquals(0, outbox.receive(retry.id(), "EVAL"));
        assertEquals(1, outbox.receive(retry.id(), retry.kind()));
        assertEquals(0, outbox.receive(retry.id(), retry.kind()));
        assertEquals(1, outbox.sent(retry.id(), retry.lease()));
        assertTrue(outbox.claim(UUID.randomUUID(), 2).isEmpty());
    }
}
