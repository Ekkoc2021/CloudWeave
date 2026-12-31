package io.cloudweave.runtime;

import io.cloudweave.cluster.ClusterRedis;
import io.cloudweave.cluster.NodeRoles;
import io.cloudweave.runtime.ReasoningEnvelope.Part;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPubSub;
import redis.clients.jedis.exceptions.JedisException;

import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.function.Consumer;

/** Best effort, live only. No Redis keys, offline backlog, history API or reply path. */
@Component
final class ReasoningRelay {
    private final ClusterRedis redis;
    private final NodeRoles nodes;
    private final ReasoningEnvelope codec;
    private volatile boolean closing;
    private volatile Jedis connection;
    private final ArrayBlockingQueue<Part> outbound = new ArrayBlockingQueue<>(256);
    private Thread subscriber;
    private Thread sender;

    ReasoningRelay(ClusterRedis redis, NodeRoles nodes, @Value("${CW_REASONING_KEY:}") String key) {
        this.nodes = nodes;
        this.redis = redis;
        boolean active = nodes.has(NodeRoles.Role.RUN) || nodes.has(NodeRoles.Role.API);
        codec = !active || key.isBlank() ? null : new ReasoningEnvelope(key, redis.reasoningTopic());
    }

    void publish(Part part) {
        // RunStore emits from a transaction. Never wait on the network or queue capacity there.
        if (sender != null && !closing && !outbound.offer(part)) redis.count("reasoning", "queueFull");
    }

    boolean receives() {
        return subscriber != null && !closing;
    }

    void start(Consumer<Part> accept) {
        if (codec == null) return;
        if (nodes.has(NodeRoles.Role.API))
            subscriber = Thread.ofPlatform().daemon().name("cw-reasoning-sub").start(() -> listen(accept));
        if (nodes.has(NodeRoles.Role.RUN))
            sender = Thread.ofPlatform().daemon().name("cw-reasoning-pub").start(this::send);
    }

    private void send() {
        while (!closing) {
            try (var client = redis.openRelayConnection()) {
                while (!closing) {
                    var part = outbound.take();
                    if (part.expires().isAfter(Instant.now())) {
                        long count = client.publish(redis.reasoningTopic(), codec.seal(part));
                        redis.count("reasoning", count == 0 ? "noSubscriber" : "sent");
                    }
                }
            } catch (GeneralSecurityException | JedisException ex) {
                // An interruption of the live channel never causes a delayed burst or replay.
                outbound.clear();
                retry();
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void retry() {
        if (closing) return;
        redis.count("reasoning", "fallback");
        try {
            Thread.sleep(1500);
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
        }
    }

    private void listen(Consumer<Part> accept) {
        while (!closing) {
            try (var client = redis.openRelayConnection()) {
                connection = client;
                if (closing) return;
                client.subscribe(new JedisPubSub() {
                    @Override public void onSubscribe(String channel, int count) {
                        redis.count("reasoning", "subscribed");
                    }

                    @Override public void onMessage(String channel, String message) {
                        try {
                            var part = codec.open(message, Instant.now());
                            if (part != null) {
                                accept.accept(part);
                                redis.count("reasoning", "received");
                            }
                        } catch (GeneralSecurityException | IllegalArgumentException badFrame) {
                            redis.count("reasoning", "invalid");
                        }
                    }
                }, redis.reasoningTopic());
            } catch (JedisException disconnected) {
                // The next subscription receives new frames only.
            } finally {
                connection = null;
            }
            retry();
        }
    }

    @PreDestroy
    void close() {
        closing = true;
        if (sender != null) sender.interrupt();
        if (subscriber != null) subscriber.interrupt();
        var current = connection;
        if (current != null) current.disconnect();
        outbound.clear();
    }
}
