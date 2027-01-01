package io.cloudweave.model;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.cloudweave.catalog.*;
import io.cloudweave.common.Fault;
import io.cloudweave.context.MemoryPlans;
import io.cloudweave.governance.*;
import io.cloudweave.identity.*;
import io.cloudweave.knowledge.RetrievalPlans;
import io.cloudweave.model.FaqRoutingProperties.Intent;
import io.cloudweave.registry.Registry;
import io.cloudweave.resilience.*;
import io.cloudweave.runtime.*;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;
import org.springframework.boot.context.properties.bind.*;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;

class FaqRoutingTest {
    private final UUID release = UUID.randomUUID();
    private final Intent intent = new Intent("telecom", "fiber", release, "apply",
            List.of("如何申请专线", "专线怎么办理"), "light@1", 20, 1200, "请联系客户经理预约勘测。");
    private final FaqRouting faq = new FaqRouting(new FaqRoutingProperties(true, 30, List.of(intent)));
    private final ModelProfile premium = profile("premium", 128);
    private final ModelProfile light = profile("light", 128);
    private final Quota pricing = quota(20, 5);

    private static ModelProfile profile(String name, int cap) {
        return new ModelProfile(name, ModelProfile.Kind.CHAT, "fixture", name, 0.0, cap, false, true);
    }

    private static Quota quota(int primary, int spare) {
        return new Quota(10, 60, 10, 10000, 0, true, 5, 5, 0, 0, 0, 0, 75, 1000,
                Map.of("fixture/premium", new Quota.Rate(primary, primary),
                        "fixture/light", new Quota.Rate(spare, spare)));
    }

    private Execution task(String text, UUID version, String project, String client, boolean assessment) {
        var actor = new Actor(project, client, "staff", true, Set.of(), Set.of());
        var run = new Run(UUID.randomUUID(), UUID.randomUUID(), "fiber", version, "running",
                Instant.now(), null, List.of(), null);
        var task = new Run.Task(run, project, client, "staff", new Run.Input(text, null, Map.of()),
                Instant.now().plusSeconds(30), null, assessment);
        var spec = new AgentSpec("FAQ", "", "办理指南", AgentSpec.Mode.CHAT, null, 1, 0, 30,
                List.of(), "", List.of(), "premium@1", List.of(), "policy@1", null, null, null, null);
        var execution = new Execution(task, actor, spec, (name, data) -> {});
        execution.messages.add(new SystemMessage(spec.instructions()));
        execution.messages.add(new UserMessage(text));
        ReflectionTestUtils.setField(execution, "quota", pricing);
        return execution;
    }

    private Execution first() {
        return task(intent.questions().getFirst(), release, "telecom", "grant", false);
    }

    private FaqRouting.Choice route(Execution e, int tokens, ModelProfile spare) {
        return faq.choose(e, intent, List.of("premium@1", "light@1"), tokens,
                ref -> ref.equals("light@1") ? spare : premium);
    }

    @Test
    void disallowsUnknownTextPersonalContextOtherProjectsReleasesAssessmentsAndDuplicateMappings() {
        assertThat(new FaqRouting(new FaqRoutingProperties(false, 0, null)).match(first())).isNull();
        assertThatThrownBy(() -> new FaqRouting(
                new FaqRoutingProperties(true, 60, List.of(intent, intent))))
                .isInstanceOf(IllegalArgumentException.class);
        for (var e : List.of(
                task("如何申请专线 WO-42", release, "telecom", "grant", false),
                task("如何申请专线", release, "other", "grant", false),
                task("如何申请专线", UUID.randomUUID(), "telecom", "grant", false),
                task("如何申请专线", release, "telecom", "grant", true)))
            assertThat(faq.match(e)).isNull();
        var withMemory = first();
        withMemory.messages.add(1, new AssistantMessage("旧上下文"));
        assertThat(faq.match(withMemory)).isNull();
    }

    @Test
    void cheaperOnlyIfAlreadyAllowedAndComparableWithEnoughSavings() {
        var e = first();
        assertThat(route(e, 100, light).preferred()).isTrue();
        assertThat(route(e, 2000, light).preferred()).isFalse();
        assertThat(route(e, 100, profile("light", 32)).preferred()).isFalse();
        assertThat(route(e, 100, profile("unpriced", 128)).preferred()).isFalse();
        assertThat(faq.choose(e, intent, List.of("premium@1"), 100, ref -> premium).preferred()).isFalse();
        ReflectionTestUtils.setField(e, "quota", quota(20, 17));
        assertThat(route(e, 100, light).preferred()).isFalse();
        ReflectionTestUtils.setField(e, "quota", quota(20, 16));
        assertThat(route(e, 100, light).preferred()).isTrue();
        ReflectionTestUtils.setField(e, "quota", Quota.defaults());
        assertThat(route(e, 100, light).preferred()).isFalse();
    }

    @Test
    void neverStoreArbitraryTextOrReuseCrossGrantOrFallback() {
        var scope = route(first(), 100, light);
        faq.confirm(scope, "light@1", "包含工单号的回答");
        faq.confirm(scope, "premium@1", intent.approvedAnswer());
        assertThat(faq.hit(scope)).isFalse();
        faq.confirm(scope, "light@1", intent.approvedAnswer());
        assertThat(faq.hit(scope)).isTrue();
        var changed = task("如何申请专线", release, "telecom", "rotated", false);
        assertThat(faq.hit(route(changed, 100, light))).isFalse();
    }

    @Test
    void realGatewayRechecksIdentityAndChargesOnlyTheFirstModelCall() {
        ModelDirectory models = mock(ModelDirectory.class);
        Ledger ledger = mock(Ledger.class);
        Attempts attempts = mock(Attempts.class);
        Registry registry = mock(Registry.class);
        Identities identities = mock(Identities.class);
        var policy = new ResiliencePolicy("tiered", 1, 20, 20, 0, 1,
                Set.of(ResiliencePolicy.Failure.TIMEOUT), List.of("light@1"), false);
        when(registry.resolve(any(), any(), any(), eq(ResiliencePolicy.class))).thenReturn(policy);
        var backend = mock(ModelPort.class);
        when(backend.observed(any())).thenReturn(backend);
        when(backend.stream(anyList(), any())).thenAnswer(call -> {
            call.<Consumer<String>>getArgument(1).accept(intent.approvedAnswer());
            return intent.approvedAnswer();
        });
        when(models.target(any(), eq("light@1"), any())).thenReturn(new ModelDirectory.Target(light, backend));
        when(models.target(any(), eq("premium@1"), any())).thenReturn(new ModelDirectory.Target(premium, null));
        when(ledger.reserve(any(), isNull())).thenAnswer(call -> {
            var request = call.<Ledger.Request>getArgument(0);
            assertThat(request.model()).isEqualTo("fixture/light");
            return new Ledger.Reservation(UUID.randomUUID(), request, null, null, 0, null, true);
        });
        var gateway = new ChatGateway(models, registry, identities, mock(RetrievalPlans.class),
                mock(MemoryPlans.class), mock(ToolInputContract.class), attempts,
                mock(CircuitBreaker.class), new ExecutionMeter(ledger), faq);
        var first = first();
        var second = task("专线怎么办理", release, "telecom", "grant", false);
        List<String> stream = new ArrayList<>();
        assertThat(gateway.stream(first, stream::add)).isEqualTo(intent.approvedAnswer());
        assertThat(gateway.stream(second, stream::add)).isEqualTo(intent.approvedAnswer());
        verify(backend, times(1)).stream(anyList(), any());
        verify(ledger, times(1)).settle(any(), anyInt(), anyInt(), anyBoolean(), eq(true), anyLong());
        verify(attempts).record(eq(second), eq("light@1"), eq(0), eq("FAQ_HIT"), anyLong());
        doThrow(Fault.forbidden()).when(identities).fresh(any());
        assertThatThrownBy(() -> gateway.stream(first(), stream::add)).isInstanceOf(Fault.class);
        assertThat(stream).containsExactly(intent.approvedAnswer(), intent.approvedAnswer());
    }

    @Test
    void bindsFromAnExternalSpringConfiguration() {
        var data = new MapConfigurationPropertySource(Map.of(
                "cw.faq-routing.enabled", "true",
                "cw.faq-routing.cache-seconds", "45",
                "cw.faq-routing.intents[0].project", "telecom",
                "cw.faq-routing.intents[0].agent", "fiber",
                "cw.faq-routing.intents[0].release", release.toString(),
                "cw.faq-routing.intents[0].key", "apply",
                "cw.faq-routing.intents[0].questions[0]", "如何申请专线",
                "cw.faq-routing.intents[0].approved-answer", intent.approvedAnswer()));
        var config = new Binder(data).bind("cw.faq-routing", FaqRoutingProperties.class).get();
        assertThat(new FaqRouting(config).match(first())).isNotNull();
    }
}
