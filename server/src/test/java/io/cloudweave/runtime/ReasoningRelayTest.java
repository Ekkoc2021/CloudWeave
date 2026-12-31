package io.cloudweave.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.cloudweave.cluster.ClusterRedis;
import io.cloudweave.cluster.NodeRoles;
import io.cloudweave.common.Json;
import io.cloudweave.runtime.ReasoningEnvelope.Part;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReasoningRelayTest {
    private static final String TOPIC = "lab:reasoning:v1";
    private static final String KEY = Base64.getEncoder().encodeToString(new byte[32]);
    private final ReasoningEnvelope codec = new ReasoningEnvelope(KEY, TOPIC);
    private final Instant now = Instant.ofEpochMilli(1_000_000);
    private final Part part = new Part(UUID.randomUUID(), UUID.randomUUID(), now.plusSeconds(120), "合成片段");

    @Test
    void newNoncePerFrameBoundedLifetimeAndRedaction() throws Exception {
        String frame = codec.seal(part);
        assertThat(frame).isNotEqualTo(codec.seal(part)).doesNotContain(part.text());
        assertThat(codec.open(frame, now)).isEqualTo(part);
        assertThat(codec.open(frame, part.expires())).isNull();
        assertThat(codec.open(frame, now.minusSeconds(6))).isNull();
        assertThat(part.toString()).doesNotContain(part.text());
    }

    @Test
    void refusesWrongNamespaceCorruptInputAndInvalidConfiguration() throws Exception {
        String frame = codec.seal(part);
        assertThatThrownBy(() -> new ReasoningEnvelope(KEY, "other").open(frame, now))
                .isInstanceOf(GeneralSecurityException.class);
        byte[] bytes = Base64.getDecoder().decode(frame);
        bytes[20] ^= 1;
        assertThatThrownBy(() -> codec.open(Base64.getEncoder().encodeToString(bytes), now))
                .isInstanceOf(GeneralSecurityException.class);
        for (String invalid : List.of("", "%", "A".repeat(18001))) {
            assertThatThrownBy(() -> codec.open(invalid, now)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new ReasoningEnvelope("AAAA", TOPIC))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void runAndApiShareOnlyAuthenticatedLiveDataAndKeepTheSameMarker() throws Exception {
        var redis = mock(ClusterRedis.class);
        when(redis.reasoningTopic()).thenReturn(TOPIC);
        var nodes = mock(NodeRoles.class);
        when(nodes.has(NodeRoles.Role.RUN)).thenReturn(true);
        var json = new Json(new ObjectMapper());
        var client = mock(redis.clients.jedis.Jedis.class);
        when(redis.openRelayConnection()).thenReturn(client);
        var relay = new ReasoningRelay(redis, nodes, KEY);
        var sender = new ReasoningWindow(json, relay);
        sender.subscribe();
        var reader = new ReasoningWindow(json, java.time.Clock.systemUTC());
        var marker = sender.remember(part.run(), Map.of("step", 1, "text", part.text()));
        var event = new Run.Event(3, ReasoningWindow.KIND, json.write(marker));
        assertThat(event.data()).doesNotContain(part.text());
        assertThat(reader.hydrate(part.run(), event)).isSameAs(event);
        var captured = ArgumentCaptor.forClass(String.class);
        try {
            verify(client, timeout(2000)).publish(eq(TOPIC), captured.capture());
        } finally {
            relay.close();
        }
        var packet = codec.open(captured.getValue(), Instant.now());
        reader.accept(packet);
        reader.accept(new Part(packet.run(), packet.id(), packet.expires(), "replacement"));
        assertThat(reader.hydrate(UUID.randomUUID(), event)).isSameAs(event);
        assertThat(reader.hydrate(packet.run(), event).data()).contains(part.text()).doesNotContain("replacement");
    }

    @Test
    void disabledByDefaultAndApiCannotPublish() {
        var redis = mock(ClusterRedis.class);
        var nodes = mock(NodeRoles.class);
        var disabled = new ReasoningRelay(redis, nodes, "");
        disabled.start(x -> fail("should be disabled"));
        disabled.publish(part);
        disabled.close();
        verifyNoInteractions(redis);
        when(redis.reasoningTopic()).thenReturn(TOPIC);
        new ReasoningRelay(redis, nodes, KEY).publish(part);
        verify(redis, never()).openRelayConnection();
    }
}
