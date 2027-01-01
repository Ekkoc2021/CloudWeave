package io.cloudweave.governance;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;

@SpringBootTest(
        properties = {
            "cw.worker-enabled=false",
            "cw.model.chat-key=integration-test-only",
            "cw.clients[0].project=window",
            "cw.clients[0].client=test",
            "cw.clients[0].user=user",
            "cw.clients[0].token=test-placeholder-for-window-lab-00001",
            "cw.clients[0].admin=true"
        })
@EnabledIfEnvironmentVariable(named = "CW_DB_TEST", matches = "true")
@Transactional
class QuotaWindowsTest {
    @Autowired JdbcTemplate db;
    private final String project = "test-" + UUID.randomUUID();

    @Test
    void detectOffsettingBucketErrorsAndRefuseCutover() {
        var now = db.queryForObject("select clock_timestamp()", Timestamp.class);
        seed(now);
        var audit = new WindowAudit(new LegacyRequests(db), new UsageReports(db));
        assertTrue(audit.inspect(project).consistent());
        db.update(
                """
update cw_quota_second set amount=amount+case when bucket=(select max(bucket) from cw_quota_second where project=? and metric='requests') then 1 else -1 end
where project=? and metric='requests' and bucket>=date_trunc('second',?::timestamptz)-interval '1 second'
""",
                project,
                project,
                now);
        assertEquals(2, audit.inspect(project).requestDifferences());
        assertEquals(0, audit.inspect(project).tokenDifferences());
        assertEquals(
                "WINDOW_MISMATCH",
                assertThrows(Fault.class, () -> audit.requireConsistent(project)).code);
        assertTrue(audit.inspect(project + "-other").consistent());
    }

    @Test
    void compactAndSeparateReadsMatchAtBothLimits() {
        db.update(
                """
insert into cw_admission(id,project,actor,kind,decision,revision,lock_us,created_at,lease_until)
select gen_random_uuid(),?,'owner','SEARCH','ALLOW',1,0,statement_timestamp()-i*interval '2 seconds',
       statement_timestamp()+interval '1 minute' from generate_series(1,4) i
""",
                project);
        var windows = new QuotaWindows(db, WindowMode.DIRECT);
        for (var mode : WindowMode.values()) {
            var summary = windows.traffic(project, "owner", mode, true);
            assertEquals(summary, windows.traffic(project, "owner", mode, false));
            assertEquals(4, summary.counts().rpm());
            assertEquals(0, summary.counts().qps());
            assertEquals(4, summary.load().project());
            assertEquals(4, summary.load().member());
            assertEquals(0, windows.traffic(project, "peer", mode, true).load().member());
            assertEquals(
                    0, windows.traffic(project + "-other", "owner", mode, true).load().project());
            assertEquals(0, new TokenWindows(db, mode).tokens(project, null, mode).used());
        }
    }

    @Autowired ProjectRules rules;
    @Autowired TransactionTemplate tx;

    @Autowired Ledger ledger;
    @Autowired io.cloudweave.common.Json json;

    private Ledger ledger(AtomicBilling.Mode mode) {
        var windows = new TokenWindows(db, WindowMode.VERIFY);
        return new Ledger(
                db,
                rules,
                windows,
                true,
                json,
                true,
                new AtomicBilling(db, tx, windows, mode, false, true));
    }

    @Test
    void threeModesRespectPricePriorityDowngradeAndSingleSettlement() {
        for (var mode : AtomicBilling.Mode.values()) {
            String p = project + "-" + mode;
            var a = new Actor(p, "test", "owner", true, Set.of(), Set.of());
            var quota =
                    new Quota(
                            1,
                            100,
                            4,
                            12,
                            1,
                            true,
                            10,
                            30,
                            0,
                            0,
                            0,
                            0,
                            80,
                            10000,
                            java.util.Map.of("a/b", new Quota.Rate(1000000, 1000000)),
                            WindowMode.VERIFY);
            rules.update(a, new io.cloudweave.registry.Registry.Change<>(0L, true, quota));
            var l = ledger(mode);
            assertEquals(
                    "PRICE_MISSING",
                    l.reserve(new Ledger.Request(p, null, "TEST", "a/c", 13, 0), null).denial());
            assertEquals(
                    "TPM_LIMIT",
                    l.reserve(new Ledger.Request(p, null, "TEST", "a/b", 13, 0), null).denial());
            var expensive = l.reserve(new Ledger.Request(p, null, "TEST", "a/b", 6, 5), null);
            assertEquals("COST_LIMIT", expensive.denial());
            var r = l.reserve(new Ledger.Request(p, null, "TEST", "a/b", 5, 5), expensive);
            assertNull(r.denial());
            l.settle(r, 3, 2, true, true, 5);
            l.settle(r, 5, 5, true, true, 7);
            var exactly = l.reserve(new Ledger.Request(p, null, "TEST", "a/b", 2, 3), null);
            assertNull(exactly.denial());
            l.settle(exactly, 1, 1, false, false, 20);
            assertEquals(
                    7000000L,
                    db.queryForObject(
                            "select cost_nano from cw_daily_cost where project=?", Long.class, p));
            db.update("update cw_quota_second set amount=0 where project=?", p);
            assertEquals(
                    "WINDOW_MISMATCH",
                    assertThrows(
                                    Fault.class,
                                    () ->
                                            l.reserve(
                                                    new Ledger.Request(
                                                            p, null, "TEST", "a/b", 1, 1),
                                                    null))
                            .code);
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void mixedVersionRaceForLastTokens() throws Exception {
        var go = new CountDownLatch(1);
        var calls = new ArrayList<Future<Ledger.Reservation>>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (var mode : AtomicBilling.Mode.values()) {
                var l = ledger(mode);
                for (int i = 0; i < 3; i++)
                    calls.add(
                            pool.submit(
                                    () -> {
                                        go.await();
                                        return l.reserve(
                                                new Ledger.Request(
                                                        project,
                                                        null,
                                                        "TEST",
                                                        "a/b",
                                                        Quota.defaults().tpm(),
                                                        0),
                                                null);
                                    }));
            }
            go.countDown();
            int accepted = 0;
            for (var call : calls) {
                var denial = call.get(15, TimeUnit.SECONDS).denial();
                if (denial == null) accepted++;
                else assertEquals("TPM_LIMIT", denial);
            }
            assertEquals(1, accepted);
            assertTrue(new WindowAudit(new LegacyRequests(db), new UsageReports(db)).inspect(project).consistent());
        } finally {
            db.update("delete from cw_usage where project=?", project);
            db.update("delete from cw_quota_second where project=?", project);
        }
    }

    @Test
    void settlementIsIdempotentAndPreservesWindow() {
        var req = new Ledger.Request(project, null, "TEST", "a/b", 12, 30);
        var r = ledger.reserve(req, null);
        assertNull(r.denial());
        ledger.settle(r, 5, 6, true, true, 3);
        ledger.settle(r, 88, 99, true, true, 4);
        assertEquals(
                11L,
                db.queryForObject(
                        "select used from cw_meter_snapshot(?,'VERIFY')", Long.class, project));
        assertTrue(new WindowAudit(new LegacyRequests(db), new UsageReports(db)).inspect(project).consistent());
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void blockedReaderUsesSnapshotAfterLock() throws Exception {
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var writer =
                    executor.submit(
                            () ->
                                    tx.executeWithoutResult(
                                            status -> {
                                                rules.billingLock(project);
                                                ledger.reserve(
                                                        new Ledger.Request(
                                                                project, null, "TEST", "a/b", 9, 2),
                                                        null);
                                                held.countDown();
                                                try {
                                                    release.await(8, TimeUnit.SECONDS);
                                                } catch (InterruptedException e) {
                                                    throw new AssertionError(e);
                                                }
                                            }));
            assertTrue(held.await(5, TimeUnit.SECONDS));
            var reader =
                    executor.submit(
                            () ->
                                    db.queryForObject(
                                            "select used from cw_meter_snapshot(?,'VERIFY')",
                                            Long.class,
                                            project));
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                while (!Boolean.TRUE.equals(
                        db.queryForObject(
                                "select exists(select from pg_locks where locktype='advisory' and"
                                    + " not granted and database=(select oid from pg_database where"
                                    + " datname=current_database()))",
                                Boolean.class))) {
                    assertTrue(System.nanoTime() < deadline);
                    Thread.sleep(10);
                }
            } finally {
                release.countDown();
            }
            writer.get(8, TimeUnit.SECONDS);
            assertEquals(11L, reader.get(8, TimeUnit.SECONDS));
        } finally {
            db.update("delete from cw_usage where project=?", project);
        }
    }

    // The two projects do not contend on a project lock. Serialize only the final cluster slot.
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void lastClusterSlotCannotBeSpentTwice() throws Exception {
        for (boolean compact : new boolean[] {false, true}) {
            var gate =
                    new Admission(
                            new QuotaWindows(db, WindowMode.SECOND),
                            rules,
                            db,
                            12,
                            1,
                            compact);
            var begin = new CountDownLatch(1);
            var outcomes = new ArrayList<Future<String>>();
            try {
                try (var pool = Executors.newFixedThreadPool(6)) {
                    for (int i = 0; i < 6; i++) {
                        var a =
                                new Actor(
                                        project + "-" + i,
                                        "test",
                                        "owner",
                                        true,
                                        Set.of(),
                                        Set.of());
                        outcomes.add(
                                pool.submit(
                                        () -> {
                                            begin.await();
                                            try {
                                                return tx.execute(
                                                        s -> {
                                                            gate.search(a);
                                                            return "ALLOW";
                                                        });
                                            } catch (Fault rejection) {
                                                return rejection.code;
                                            }
                                        }));
                    }
                    begin.countDown();
                    var decisions = new ArrayList<String>();
                    for (var task : outcomes) decisions.add(task.get(15, TimeUnit.SECONDS));
                    assertEquals(1, decisions.stream().filter("ALLOW"::equals).count());
                    assertEquals(5, decisions.stream().filter("CLUSTER_LIMIT"::equals).count());
                }
            } finally {
                db.update("delete from cw_admission where project like ?", project + "-%");
                db.update("delete from cw_quota_second where project like ?", project + "-%");
            }
        }
    }

    private void seed(Timestamp now) {
        db.update(
                """
insert into cw_usage(id,project,origin,model,revision,decision,input_rate,output_rate,
    reserved_input,reserved_output,input_tokens,output_tokens,cost_nano,basis,outcome,lock_us,created_at)
select gen_random_uuid(),?,'TEST','test',1,'ALLOW',0,0,2,3,2,3,0,'RESERVED','PENDING',0,
    ?::timestamptz + i*interval '1 microsecond'
from unnest(array[-60000001,-60000000,-59999999,-59500001,-59500000,-59499999,-1000000,-1,0]) i
""",
                project,
                now);
        db.update(
                """
                insert into cw_admission(id,project,actor,kind,decision,revision,lock_us,created_at)
                select id,project,'owner','RUN','ALLOW',1,0,created_at from cw_usage where project=?
                """,
                project);
    }

    @Test
    void exactExclusiveEdgeCorrectionMoveAndDelete() {
        var now =
                db.queryForObject(
                        "select date_trunc('second',clock_timestamp())+interval '500 milliseconds'",
                        Timestamp.class);
        seed(now);
        var windows = new TokenWindows(db, WindowMode.VERIFY);
        var requests = new QuotaWindows(db, WindowMode.VERIFY);
        assertEquals(35, windows.tokens(project, now));
        for (int millis = -1300; millis < 1400; millis += 17) {
            var at = new Timestamp(now.getTime() + millis);
            windows.tokens(project, at);
            Boolean same =
                    db.queryForObject(
                            """
select cw_quota_window(?,'requests',?::timestamptz-interval '60 seconds')=
    (select count(*) from cw_admission where project=? and decision='ALLOW'
        and created_at>?::timestamptz-interval '60 seconds')
""",
                            Boolean.class,
                            project,
                            at,
                            project,
                            at);
            assertEquals(true, same);
        }
        db.update("update cw_usage set output_tokens=1 where project=?", project);
        assertEquals(21, windows.tokens(project, now));
        db.update("update cw_usage set project=? where project=?", project + "-next", project);
        assertEquals(0, windows.tokens(project, now));
        assertEquals(21, windows.tokens(project + "-next", now));
        db.update("delete from cw_usage where project=?", project + "-next");
        assertEquals(0, windows.tokens(project + "-next", now));
        db.update("update cw_admission set decision='DENIED' where project=?", project);
        assertEquals(0, requests.admissions(project).rpm());
        db.update("delete from cw_admission where project=?", project);
        assertEquals(0, requests.admissions(project).rpm());
    }

    @Test
    void verificationFailsClosedAndDirectCanRecover() {
        var now = db.queryForObject("select clock_timestamp()", Timestamp.class);
        seed(now);
        db.update("update cw_quota_second set amount=0 where project=?", project);
        var safe = new QuotaWindows(db, WindowMode.VERIFY);
        assertEquals(
                "WINDOW_MISMATCH", assertThrows(Fault.class, () -> safe.admissions(project)).code);
        assertThrows(Fault.class, () -> new TokenWindows(db, WindowMode.VERIFY).tokens(project, now));
        assertEquals(35, new TokenWindows(db, WindowMode.DIRECT).tokens(project, now));
    }
}
