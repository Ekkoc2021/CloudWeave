package io.cloudweave.cluster;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

@org.springframework.test.annotation.DirtiesContext
@SpringBootTest(properties = {"cw.node.roles=API", "spring.datasource.hikari.maximum-pool-size=3", "CW_SETUP_TOKEN=integration-test-only-00000000000000001"})
@EnabledIfEnvironmentVariable(named = "CW_DB_TEST", matches = "true")
class JobOutboxTest {
    @Autowired JdbcTemplate db;
    @Autowired TransactionTemplate tx;
    @Autowired ScheduledAnnotationBeanPostProcessor scheduler;

    private JobOutbox box() {
        return new LegacyJobStore(db, new RocketSettings(true, "offline", "cw-test", false, 2, 1));
    }

    @Test void apiNodeRegistersOnlyLocalExpiration() {
        var jobs = scheduler.getScheduledTasks();
        assertEquals(1, jobs.size(), jobs.toString());
        assertTrue(jobs.iterator().next().toString().contains("ReasoningWindow"));
    }

    @Test void rejectSplitWriteAndRollbackTogether() {
        var id = UUID.randomUUID();
        var b = box();
        assertThrows(IllegalStateException.class, () -> b.append(id, JobSignal.Kind.INGEST));
        tx.executeWithoutResult(status -> {
            b.append(id, JobSignal.Kind.INGEST);
            status.setRollbackOnly();
        });
        assertEquals(0, db.queryForObject("select count(*) from cw_job_outbox where id=?", Integer.class, id));
    }

    @Test @Transactional void staleAckCannotCompleteNewLeaseAndDuplicateIsIgnored() {
        var id = UUID.randomUUID();
        var b = box();
        b.append(id, JobSignal.Kind.INGEST);
        var first = b.claim().orElseThrow();
        assertEquals(id, first.signal().id());
        assertTrue(b.claim().isEmpty());
        expire(id);
        var second = b.claim().orElseThrow();
        b.sent(first);
        assertNull(db.queryForObject("select sent_at from cw_job_outbox where id=?", Object.class, id));
        assertFalse(b.receive(new JobSignal(id, JobSignal.Kind.EVAL)));
        assertTrue(b.receive(second.signal()));
        assertFalse(b.receive(second.signal()));
        b.sent(second);
        assertTrue(b.claim().isEmpty());
    }

    @Test @Transactional void exhaustedRetryAndLateArrival() {
        var b = box();
        UUID id = UUID.randomUUID();
        b.append(id, JobSignal.Kind.EVAL);
        b.failed(b.claim().orElseThrow(), "timeout");
        assertTrue(b.claim().isEmpty());
        expire(id);
        var retry = b.claim().orElseThrow();
        b.failed(retry, "timeout");
        assertNotNull(db.queryForObject("select dead_at from cw_job_outbox where id=?", Object.class, id));
        expire(id);
        assertTrue(b.claim().isEmpty());
        assertTrue(b.receive(retry.signal()));
        assertNull(db.queryForObject("select dead_at from cw_job_outbox where id=?", Object.class, id));
    }

    private void expire(UUID id) {
        db.update("update cw_job_outbox set next_at=now()-interval '1 second' where id=?", id);
    }
}
