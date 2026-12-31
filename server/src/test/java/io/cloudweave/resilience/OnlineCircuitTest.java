package io.cloudweave.resilience;

import io.cloudweave.cluster.OnlineFixture;
import io.cloudweave.cluster.OnlineStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OnlineCircuitTest {
    @Test
    void failureNeverFallsBackToTheManagementDatabase() {
        var primary = mock(JdbcTemplate.class);
        var online = mock(OnlineStore.class);
        when(online.jdbc()).thenReturn(mock(JdbcTemplate.class));
        when(online.transaction(any())).thenThrow(new IllegalStateException("offline"));
        var breaker = new CircuitBreaker(primary, mock(PlatformTransactionManager.class), Optional.of(online));
        assertThatThrownBy(() -> breaker.acquire(new CircuitBreaker.Key("lab","chat","provider","model")))
                .isInstanceOf(IllegalStateException.class).hasMessage("offline");
        verifyNoInteractions(primary);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CW_ONLINE_TEST_DB", matches = "cw_schema_105[a-z0-9_]+")
    void openAndHalfOpenAreSharedAcrossRuntimeAndToolConnections() {
        var primary = mock(JdbcTemplate.class);
        var transactions = mock(PlatformTransactionManager.class);
        var online = new OnlineFixture("runtime");
        var runtime = new CircuitBreaker(primary, transactions, Optional.of(online));
        var tool = new CircuitBreaker(primary, transactions, Optional.of(new OnlineFixture("tool")));
        var key = new CircuitBreaker.Key(UUID.randomUUID().toString(), "chat", "provider", "model");
        var first = runtime.acquire(key).orElseThrow();
        var late = tool.acquire(key).orElseThrow();
        runtime.finish(first, true, 1, 120);
        tool.finish(late, false, 1, 120);
        assertThat(tool.acquire(key)).isEmpty();
        assertThat(runtime.list(key.project())).hasSize(1);
        online.jdbc().update("update cw_breaker set open_until=clock_timestamp() where project=?", key.project());
        var probe = tool.acquire(key).orElseThrow();
        assertThat(probe.probe()).isTrue();
        assertThat(runtime.acquire(key)).isEmpty();
        tool.finish(probe, false, 1, 120);
        assertThat(runtime.list(key.project())).isEmpty();
        verifyNoInteractions(primary, transactions);
    }
}
