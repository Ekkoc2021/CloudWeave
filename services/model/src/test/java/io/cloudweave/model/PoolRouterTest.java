package io.cloudweave.model;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static io.cloudweave.model.PoolCatalogTest.*;
import io.cloudweave.common.Fault;
import io.cloudweave.registry.RegistryPort;
import io.cloudweave.resilience.ResiliencePolicy.Failure;
import org.junit.jupiter.api.*;
import org.springframework.ai.chat.messages.UserMessage;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.*;

class PoolRouterTest {
    private final PoolCatalog catalog = mock(PoolCatalog.class);
    private final ProviderPermits permits = mock(ProviderPermits.class);
    private final ProviderPermits.Lease lease = mock(ProviderPermits.Lease.class);
    private final ModelClientFactory factory = mock(ModelClientFactory.class);
    private final ModelPort backend = mock(ModelPort.class);
    private final ModelProfile profile = new ModelProfile("chat",ModelProfile.Kind.CHAT,"chat","lab",null,100,true,true,true);
    private final ProviderSettings.Backend config = new ProviderSettings.Backend("lab","chat",profile.kind(),
            "https://example.invalid","legacy",Set.of("lab"));
    private final io.micrometer.core.instrument.simple.SimpleMeterRegistry meters =
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
    private final PoolRouter router = new PoolRouter(catalog,permits,factory,new PoolTelemetry(meters));
    private final PoolRouter.Request request = new PoolRouter.Request(OWNER,profile,config);
    private final PooledModel model = new PooledModel(router,request,false,(a,b)->{},null);
    private final PoolProperties.Group backup = new PoolProperties.Group("backup","chat",Set.of("lab"),4,10,5000,30,0,0);
    private final PoolRevision.Entry primary = new PoolRevision.Entry("a","quota",90,true,"first");
    private final PoolRevision.Entry secondary = new PoolRevision.Entry("b","backup",10,true,"second");

    private void active(PoolRevision.Strategy strategy, PoolRevision.Entry... entries) {
        when(catalog.current(OWNER)).thenReturn(new RegistryPort.Item<>("project",1,1,true,
                new PoolRevision(List.of(entries),strategy),Instant.now(),"owner"));
    }

    @BeforeEach void init() {
        active(PoolRevision.Strategy.PRIORITY,primary,secondary);
        when(permits.reason(any())).thenReturn(ProviderPermits.Cooldown.READY);
        when(catalog.groups("lab","chat")).thenReturn(List.of(GROUP,backup));
        when(catalog.open(any(),any(),any())).thenAnswer(x -> ((PoolRevision.Entry)x.getArgument(2)).id());
        when(permits.acquire(any(),any(),any(),anyBoolean(),anyInt())).thenReturn(lease);
        when(factory.create(any(),any())).thenReturn(backend);
        when(backend.observed(any())).thenReturn(backend);
        when(backend.withThinking(any())).thenReturn(backend);
    }

    @Test void metricsAreBoundedAndLocalDenialHasNoProviderTime() {
        active(PoolRevision.Strategy.PRIORITY);
        assertThrows(Fault.class, () -> model.stream(List.of(),p->{}));
        assertEquals(1,meters.get("cw.provider.total").tag("outcome","unavailable").timer().count());
        assertNull(meters.find("cw.provider.upstream").timer());
        active(PoolRevision.Strategy.PRIORITY,primary);
        when(backend.stream(any(),any())).thenAnswer(x -> {
            var forward = x.<Consumer<String>>getArgument(1);
            forward.accept("sensitive-output");
            forward.accept("second");
            return "done";
        });
        model.stream(List.of(),p->{});
        assertEquals(1,meters.get("cw.provider.first.answer").timer().count());
        assertEquals(1,meters.get("cw.provider.upstream").timer().count());
        meters.getMeters().forEach(metric -> metric.getId().getTags().forEach(tag ->
                assertTrue(Set.of("kind","lane","outcome").contains(tag.getKey()))));
    }

    @Test void embeddingClassificationSurvivesSanitizedWrapper() {
        var failure = new Fault(503,"EMBEDDING_FAILED","temporary");
        failure.initCause(new ProviderErrors.Remote(new ProviderErrors.Problem(Failure.RATE_LIMIT,4500,
                new Fault(503,"MODEL_RATE_LIMIT","limited"))));
        when(backend.embedBatch(any())).thenThrow(failure);
        assertThrows(Fault.class, () -> model.embedBatch(List.of("sample")));
        verify(permits).cool(anyString(),eq(4500L),eq(ProviderPermits.Cooldown.THROTTLE));
    }

    @Test void leastBusyUsesRatioAndNotAbsoluteOccupancy() {
        active(PoolRevision.Strategy.LEAST_BUSY,primary,secondary);
        when(permits.active("quota")).thenReturn(1);
        when(permits.active("backup")).thenReturn(1);
        model.stream(List.of(new UserMessage("hello")),part->{});
        verify(catalog).open("lab",backup,secondary);
        verify(lease).close();
    }

    @Test void fullAccountSkipsSiblingsBeforeAnyNetworkCall() {
        active(PoolRevision.Strategy.PRIORITY,primary,new PoolRevision.Entry("sib","quota",60,true,"third"),secondary);
        when(permits.acquire(eq("quota"),any(),any(),anyBoolean(),anyInt()))
                .thenThrow(new Fault(429,"PROVIDER_RPM_LIMIT","full"));
        model.decide(List.of(),List.of());
        verify(permits,times(1)).acquire(eq("quota"),any(),any(),anyBoolean(),anyInt());
        verify(catalog).open("lab",backup,secondary);
        verify(backend).decide(any(),any());
    }

    @Test void noReplayAfterFirstOutputAndHonorProviderDelay() {
        var failure = new ProviderErrors.Remote(new ProviderErrors.Problem(Failure.RATE_LIMIT,5300,
                new Fault(503,"MODEL_RATE_LIMIT","limited")));
        when(backend.stream(any(),any())).thenAnswer(x -> {
            x.<Consumer<String>>getArgument(1).accept("one");
            throw failure;
        });
        var out = new ArrayList<String>();
        assertThrows(ProviderErrors.Remote.class, () -> model.stream(List.of(),out::add));
        assertEquals(List.of("one"),out);
        verify(backend,times(1)).stream(any(),any());
        verify(permits).cool(anyString(),eq(5300L),eq(ProviderPermits.Cooldown.THROTTLE));
        verify(lease).close();
    }

    @Test void cooldownKeepsTheCauseForAnotherInstancesFallbackPolicy() {
        when(permits.reason(any())).thenReturn(ProviderPermits.Cooldown.SERVER);
        var failure = assertThrows(ProviderErrors.Remote.class, () -> model.stream(List.of(),p->{}));
        assertEquals(Failure.SERVER,ProviderErrors.classify(failure).reason());
        assertEquals("MODEL_POOL_COOLING",failure.problem.fault().code);
        verifyNoInteractions(factory);
    }

    @Test void emptyAndCoolingPoolsCannotFallBackToLegacyKey() {
        when(permits.cooling(any())).thenReturn(true);
        assertEquals("MODEL_POOL_COOLING",assertThrows(Fault.class, ()->model.stream(List.of(),p->{})).code);
        active(PoolRevision.Strategy.WEIGHTED);
        assertEquals("MODEL_POOL_EMPTY",assertThrows(Fault.class, ()->model.stream(List.of(),p->{})).code);
        verifyNoInteractions(factory);
    }

    @Test void receiptIsForwardedAndUsedOnce() {
        var seen = new AtomicInteger();
        when(backend.observed(any())).thenAnswer(x -> {
            x.<BiConsumer<Integer,Integer>>getArgument(0).accept(42,8);
            return backend;
        });
        model.observed((a,b)->seen.addAndGet(a+b)).withThinking(p->{}).decide(List.of(),List.of());
        assertEquals(50,seen.get());
        verify(lease).used(50);
        verify(lease).close();
    }

    @Test void assessmentIsPreservedThroughObservedAndThinkingDecorators() {
        model.forAssessment().observed((a,b)->{}).withThinking(p->{}).decide(List.of(),List.of());
        verify(permits).acquire(eq("quota"),any(),eq("lab"),eq(true),anyInt());
    }

    @Test void lostLeaseSuppressesNextFrame() {
        doNothing().doThrow(new Fault(503,"PROVIDER_LEASE_LOST","lost")).when(lease).check();
        when(backend.stream(any(),any())).thenAnswer(x -> {
            x.<Consumer<String>>getArgument(1).accept("late");
            return "late";
        });
        assertThrows(Fault.class, ()->model.stream(List.of(),p->fail()));
        verify(lease).close();
    }
}
