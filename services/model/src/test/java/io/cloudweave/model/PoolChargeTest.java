package io.cloudweave.model;

import io.cloudweave.common.Fault;
import io.cloudweave.governance.BillingPort;
import io.cloudweave.governance.Quota;
import io.cloudweave.registry.RegistryPort;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.UserMessage;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static io.cloudweave.model.PoolCatalogTest.GROUP;
import static io.cloudweave.model.PoolCatalogTest.OWNER;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class PoolChargeTest {
    private final BillingPort ledger = mock(BillingPort.class);
    private final PoolCatalog catalog = mock(PoolCatalog.class);
    private final ProviderPermits permits = mock(ProviderPermits.class);
    private final ModelClientFactory factory = mock(ModelClientFactory.class);
    private final ModelProfile profile = new ModelProfile("chat", ModelProfile.Kind.CHAT,
            "chat", "lab", null, 100, true, true, false);
    private final BillingPort.Reservation ticket = new BillingPort.Reservation(UUID.randomUUID(),
            new BillingPort.Request("lab", null, "PROBE", "chat/lab", 8, 100),
            new Quota.Rate(1, 1), LocalDate.now(), 108, null, false);
    private ModelPort local;

    @BeforeEach void configure() {
        var router = new PoolRouter(catalog, permits, factory, new PoolTelemetry(new SimpleMeterRegistry()));
        var backend = new ProviderSettings.Backend("lab", "chat", profile.kind(),
                "https://example.invalid", "", Set.of("lab"));
        local = new PooledModel(router, new PoolRouter.Request(OWNER, profile, backend), false, (a,b) -> {}, null);
        var entry = new PoolRevision.Entry("line", GROUP.id(), 100, true, "sealed");
        when(catalog.current(OWNER)).thenReturn(new RegistryPort.Item<>("project", 1, 1, true,
                new PoolRevision(List.of(entry), PoolRevision.Strategy.PRIORITY), Instant.now(), "owner"));
        when(catalog.groups("lab", "chat")).thenReturn(List.of(GROUP));
        when(permits.reason(any())).thenReturn(ProviderPermits.Cooldown.READY);
    }

    private void invoke() {
        assertThrows(RuntimeException.class, () -> new MeasuredCall(ledger).call(ticket, local,
                port -> port.stream(List.of(new UserMessage("专线工单")), part -> {})));
    }

    @ParameterizedTest
    @ValueSource(strings = {"MODEL_POOL_EMPTY", "MODEL_POOL_COOLING", "PROVIDER_PROJECT_LIMIT",
            "PROVIDER_ONLINE_RESERVED", "PROVIDER_QUOTA_UNAVAILABLE", "PROVIDER_CONCURRENT_LIMIT",
            "PROVIDER_RPM_LIMIT", "PROVIDER_TPM_LIMIT"})
    void rejectionBeforeDispatchReleasesTheReservation(String code) {
        switch (code) {
            case "MODEL_POOL_EMPTY" -> when(catalog.current(OWNER)).thenReturn(null);
            case "MODEL_POOL_COOLING" -> when(permits.cooling(any())).thenReturn(true);
            default -> when(permits.acquire(any(), any(), any(), anyBoolean(), anyInt()))
                    .thenThrow(new Fault(code.endsWith("UNAVAILABLE") ? 503 : 429, code, "rejected"));
        }
        invoke();
        verify(ledger).cancel(eq(ticket), anyLong(), isNull());
        verifyNoMoreInteractions(ledger);
        verifyNoInteractions(factory);
    }

    @Test void identicalFailureAfterDispatchRemainsEstimated() {
        var backend = mock(ModelPort.class);
        when(permits.acquire(any(), any(), any(), anyBoolean(), anyInt()))
                .thenReturn(mock(ProviderPermits.Lease.class));
        when(catalog.open(any(), any(), any())).thenReturn("synthetic");
        when(factory.create(any(), any())).thenReturn(backend);
        when(backend.observed(any())).thenReturn(backend);
        when(backend.stream(any(), any())).thenThrow(new Fault(429, "PROVIDER_PROJECT_LIMIT", "late"));
        invoke();
        verify(backend).stream(any(), any());
        verify(ledger).settle(eq(ticket), eq(8), eq(100), eq(false), eq(false), anyLong());
        verifyNoMoreInteractions(ledger);
    }
}
