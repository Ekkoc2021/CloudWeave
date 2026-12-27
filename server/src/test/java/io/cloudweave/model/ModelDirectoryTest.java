package io.cloudweave.model;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;

import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

class ModelDirectoryTest {
    private static Actor actor(String project) {
        return new Actor(project, "web", "test", true, Set.of(), Set.of());
    }

    private ModelDirectory directory(String key, ModelClientFactory factory) {
        var models =
                new ModelProperties(
                        "chat-v1",
                        key,
                        "https://chat.example.com",
                        "embed-v1",
                        "",
                        "https://embed.example.com");
        return new ModelDirectory(null, models, new ProviderSettings(List.of(), false), factory);
    }

    @Test
    void unconfiguredDefaultsFailBeforeCreatingAnyClients() {
        var d = directory("  ", (p, b) -> fail("factory must not be called"));
        for (var kind : ModelProfile.Kind.values()) {
            assertThatThrownBy(() -> d.target(actor("a"), null, kind))
                    .isInstanceOf(Fault.class)
                    .hasMessageContaining("凭证");
        }
    }

    @Test
    void onlyReuseClientInsideOwnProject() {
        var calls = new AtomicInteger();
        var d =
                directory(
                        "fixture-only",
                        (profile, backend) -> {
                            calls.incrementAndGet();
                            assertThat(backend.alias()).isEqualTo("chat");
                            return mock(ModelPort.class);
                        });
        var first = d.target(actor("a"), null, ModelProfile.Kind.CHAT);
        assertThat(d.target(actor("a"), null, ModelProfile.Kind.CHAT).client())
                .isSameAs(first.client());
        assertThat(d.target(actor("b"), null, ModelProfile.Kind.CHAT).client())
                .isNotSameAs(first.client());
        assertThat(calls.get()).isEqualTo(2);
    }
}
