package io.cloudweave.governance;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.cloudweave.common.Fault;
import io.cloudweave.transport.Channel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.context.ApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.KeyPairGenerator;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Base64;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class UnsentBillingTest {
    private final BillingPort.Reservation ticket = new BillingPort.Reservation(UUID.randomUUID(),
            new BillingPort.Request("project", null, "CHAT", "model/v1", 3, 7),
            new Quota.Rate(2, 3), LocalDate.now(ZoneOffset.UTC), 27L, null, false);

    @Test void missingProofAndContradictoryEvidenceAreRejectedBeforeSql() {
        var ledger = mock(BillingPort.class);
        var db = mock(JdbcTemplate.class);
        var meter = new InferenceMeter(ledger, db);
        assertThrows(Fault.class, () -> meter.settle(new BillingPort.Settlement(ticket, 0, 0, true, false, 4)));
        assertThrows(Fault.class, () -> meter.settle(new BillingPort.Settlement(ticket, 0, 0, false, false, 4, "invalid")));
        for (var inconsistent : List.of(
                new BillingPort.Settlement(ticket, 3, 7, false, false, 4, "proof"),
                new BillingPort.Settlement(ticket, 0, 0, false, true, 4, "proof"),
                new BillingPort.Settlement(ticket, 0, 0, true, false, 4, "proof"))) {
            assertThrows(Fault.class, () -> meter.settle(inconsistent, (proof, expected) -> true));
        }
        verifyNoInteractions(ledger, db);
    }

    @ParameterizedTest
    @CsvSource({"COMPAT,false", "COMPAT,true", "EXPLICIT,true", "ATOMIC,true"})
    @EnabledIfEnvironmentVariable(named = "CW_BILLING_TEST_PORT", matches = "[1-9][0-9]{3,4}")
    void cancelOnceRefundsOriginalSecondAndUtcDay(AtomicBilling.Mode mode, boolean fused) throws Exception {
        String schema = "billing_" + UUID.randomUUID().toString().replace("-", "");
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:postgresql://127.0.0.1:" + System.getenv("CW_BILLING_TEST_PORT")
                + "/postgres?currentSchema=" + schema);
        config.setUsername(System.getenv("CW_BILLING_TEST_USER"));
        config.setPassword(System.getenv("CW_BILLING_TEST_PASS"));
        config.setMaximumPoolSize(2);
        try (var source = new HikariDataSource(config)) {
            var db = new JdbcTemplate(source);
            db.execute("create schema " + schema);
            try {
                var tx = new TransactionTemplate(new JdbcTransactionManager(source));
                db.execute("create table cw_run(id uuid primary key,project text,conversation_id uuid,created_at timestamptz)");
                for (var file : List.of("V10__governance.sql", "V18__quota_windows.sql", "V19__meter_snapshot.sql",
                        "V21__atomic_billing.sql")) {
                    var sql = new ClassPathResource("db/migration/" + file).getContentAsString(StandardCharsets.UTF_8);
                    tx.executeWithoutResult(s -> db.execute(sql));
                }
                // Seed an already-booked ticket. Use the original UTC day even if this test spans midnight.
                db.update("""
                        insert into cw_usage(id,project,origin,model,revision,decision,input_rate,output_rate,
                           reserved_input,reserved_output,input_tokens,output_tokens,cost_nano,basis,outcome,lock_us,created_at)
                        values(?,'project','CHAT','model/v1',1,'ALLOW',2,3,3,7,3,7,27,'RESERVED','PENDING',0,clock_timestamp())
                        """, ticket.id());
                var day = db.queryForObject("select (created_at at time zone 'UTC')::date from cw_usage", LocalDate.class);
                var original = new BillingPort.Reservation(ticket.id(), ticket.request(), ticket.rate(), day, 27L, null, false);
                db.update("insert into cw_daily_cost values('project',?,27)", day);
                var windows = new TokenWindows(db, WindowMode.VERIFY);
                var ledger = new Ledger(db, mock(ProjectRulesPort.class), windows, true, null, fused,
                        new AtomicBilling(db, tx, windows, mode, false, fused));
                var meter = new InferenceMeter(ledger, db);
                var generator = KeyPairGenerator.getInstance("Ed25519");
                var model = generator.generateKeyPair();
                var runtime = generator.generateKeyPair();
                var peers = "model=" + encoded(model.getPublic()) + ",runtime=" + encoded(runtime.getPublic());
                var caller = channel("runtime", runtime.getPrivate(), peers);
                var provider = channel("model", model.getPrivate(), peers);
                var endpoint = new ChargeEndpoint().modelCharges(mock(ApplicationContext.class),
                        provider, null, meter, null).getRef();
                var remote = new RemoteBilling(caller, null, tx.getTransactionManager());
                ReflectionTestUtils.setField(remote, "stub", endpoint);
                var proof = Base64.getEncoder().encodeToString(provider.request("model.notSent",
                        BillingPort.Refusal.of(original)).toByteArray());
                assertEquals(10, db.queryForObject("select amount from cw_quota_second", Integer.class));
                assertEquals(403, assertThrows(Fault.class, () -> remote.cancel(original, 9, "invalid")).status);
                assertEquals(27L, db.queryForObject("select cost_nano from cw_daily_cost", Long.class));
                remote.cancel(original, 9, proof);
                remote.cancel(original, 9, proof);
                ledger.settle(original, 3, 7, false, false, 16);
                assertEquals(0, db.queryForObject("select amount from cw_quota_second", Integer.class));
                assertEquals(0L, db.queryForObject("select cost_nano from cw_daily_cost", Long.class));
                assertEquals("NONE/REJECTED/0/0/0", db.queryForObject(
                        "select concat_ws('/',basis,outcome,input_tokens,output_tokens,cost_nano) from cw_usage", String.class));
                assertEquals(0L, new UsageReports(db).differences("project"));
            } finally {
                db.execute("drop schema " + schema + " cascade");
            }
        }
    }

    private static String encoded(Key key) {
        return Base64.getEncoder().encodeToString(key.getEncoded());
    }

    private static Channel channel(String domain, Key key, String peers) throws Exception {
        var env = new MockEnvironment().withProperty("cw.domain", domain)
                .withProperty("cw.rpc.private", encoded(key)).withProperty("cw.rpc.peers", peers);
        return new Channel(env, new ObjectMapper().findAndRegisterModules());
    }
}
