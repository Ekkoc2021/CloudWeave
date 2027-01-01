package io.cloudweave.governance;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class IsolatedMeterTest {
    @Test
    void rejectNegativeInputAndCrossProjectDowngradeBeforeAnyWrite() {
        var ledger = mock(BillingPort.class);
        var db = mock(JdbcTemplate.class);
        var meter = new InferenceMeter(ledger, db);
        var request = new BillingPort.Request("alpha", null, "TEST", "fixture/v1", -1, 0);
        assertThatThrownBy(() -> meter.book(new BillingPort.Book(request, null))).isInstanceOf(Fault.class);
        var prior = new BillingPort.Reservation(UUID.randomUUID(), request, null, null, 0, "TPM_LIMIT", true);
        var other = new BillingPort.Request("beta", null, "TEST", "fixture/v1", 1, 1);
        assertThatThrownBy(() -> meter.book(new BillingPort.Book(other, prior))).isInstanceOf(Fault.class);
        verifyNoInteractions(db, ledger);
    }

    @Test
    void reportsRefuseOversizedBatchBeforeExecutingSql() {
        var db = mock(JdbcTemplate.class);
        var ids = java.util.stream.Stream.generate(UUID::randomUUID).limit(UsageData.MAX_BATCH + 1)
                .collect(java.util.stream.Collectors.toSet());
        assertThatThrownBy(() -> new UsageReports(db).totals(new UsageData.Batch("alpha", ids)))
                .isInstanceOf(Fault.class);
        verifyNoInteractions(db);
    }

    @ParameterizedTest
    @CsvSource({"COMPAT,false", "COMPAT,true", "ATOMIC,true"})
    @EnabledIfEnvironmentVariable(named = "CW_STORE118_JDBC", matches = "jdbc:postgresql://127[.]0[.]0[.]1:[0-9]+/cw_schema_[a-z0-9_]+")
    void verifyRatesSettlementAndScopeThroughActualModelLogin(AtomicBilling.Mode mode, boolean fused) {
        String url = System.getenv("CW_STORE118_JDBC");
        String user = url.substring(url.lastIndexOf('/') + 1) + "_model";
        var source = new DriverManagerDataSource(url, user, System.getenv("CW_MODEL_DB_PASSWORD"));
        var db = new JdbcTemplate(source);
        var manager = new JdbcTransactionManager(source);
        var tx = new TransactionTemplate(manager);
        var rules = mock(ProjectRulesPort.class);
        var windows = new TokenWindows(db, WindowMode.VERIFY);
        var json = new Json(new ObjectMapper());
        var project = "meter-" + UUID.randomUUID();
        var quota = new Quota(100, 3000, 12, 12, 1, true, 10, 30, 0, 0, 0, 0, 80, 10000,
                Map.of("fixture/v1", new Quota.Rate(2, 3)), WindowMode.VERIFY);
        when(rules.current(project)).thenReturn(new ProjectRulesPort.Version(2, quota));
        var rates = new RateProjection(db, json, rules, manager);
        var reports = new UsageReports(db);
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            assertThat(db.queryForObject("select current_user", String.class)).isEqualTo(user);
            rates.verify(project); // replay missed projection before admitting traffic
            assertThat(rates.apply(new BillingPort.Rate(project, 1, Quota.defaults()))).isTrue();
            assertThat(rates.apply(new BillingPort.Rate(project, 2, quota))).isTrue();
            assertThatThrownBy(() -> rates.apply(new BillingPort.Rate(project, 2, Quota.defaults())))
                    .isInstanceOf(Fault.class);
            var atomic = new AtomicBilling(db, tx, windows, mode, true, fused);
            var ledger = new Ledger(db, rules, windows, true, json, fused, atomic);
            ledger.syncPolicy(rates);
            var meter = new InferenceMeter(ledger, db);
            var task = UUID.randomUUID();
            var command = new BillingPort.Request(project, task, "TEST", "fixture/v1", 3, 7);
            var ticket = meter.book(new BillingPort.Book(command, null));
            assertThat(ticket.reserved()).isEqualTo(27);
            var other = new BillingPort.Reservation(ticket.id(), command, new Quota.Rate(1, 1),
                    ticket.day(), 10, null, true);
            assertThatThrownBy(() -> meter.settle(new BillingPort.Settlement(other, 3, 1, true, true, 12)))
                    .isInstanceOf(Fault.class);
            var receipt = new BillingPort.Settlement(ticket, 3, 1, true, true, 12);
            meter.settle(receipt);
            meter.settle(receipt);
            assertThat(reports.differences(project)).isZero();
            var cost = reports.totals(new UsageData.Batch(project, Set.of(task))).bills().get(task);
            assertThat(cost.tokens()).isEqualTo(4);
            assertThat(cost.cost()).isEqualTo(9);
            assertThat(cost.calls()).isOne();
            assertThat(reports.totals(new UsageData.Batch("other", Set.of(task))).bills()).isEmpty();
            assertThat(reports.overview(new UsageData.Window(project, 5)).recent()).hasSize(1);
            assertThat(reports.trace(new UsageData.Trace(project, task)).values()).hasSize(1);
            assertThat(reports.statement(new UsageData.DateRange(project, ticket.day())).values())
                    .containsEntry("differenceNano", 0L).containsEntry("counterNano", 9L);
            var limited = meter.book(new BillingPort.Book(command, null));
            assertThat(limited.denial()).isEqualTo("TPM_LIMIT");
            var fallback = new BillingPort.Request(project, task, "TEST", "fixture/v1", 1, 1);
            var recovered = meter.book(new BillingPort.Book(fallback, limited));
            assertThat(recovered.denial()).isNull();
            assertThat(recovered.reserved()).isEqualTo(5);
            assertThat(reports.statement(new UsageData.DateRange(project, ticket.day())).values())
                    .containsEntry("counterNano", 14L).containsEntry("differenceNano", 0L);
            assertThat(reports.totals(new UsageData.Batch(project, Set.of(task))).bills().get(task).tokens())
                    .isEqualTo(6L);
            verify(rules, times(4)).current(project); // one initial synchronization plus three bookings
        });
        assertThat(db.queryForObject("select count(*) from cw_project_rate where project=?", Long.class, project))
                .isZero();
    }
}
