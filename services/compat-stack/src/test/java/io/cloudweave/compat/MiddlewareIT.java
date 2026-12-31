package io.cloudweave.compat;

import com.github.benmanes.caffeine.cache.Caffeine;
import org.apache.rocketmq.client.consumer.DefaultLitePullConsumer;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import redis.clients.jedis.Jedis;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Explicit opt-in integration tests against isolated fixtures. No production defaults. */
class MiddlewareIT {
    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + key);
        return value;
    }

    @Test
    @Timeout(15)
    void staleComputationCannotOverwriteNewSnapshot() {
        String prefix = "cw:compat:" + UUID.randomUUID();
        var local = Caffeine.newBuilder().maximumSize(2).<String, String>build();
        try (var redis = new Jedis("127.0.0.1", Integer.parseInt(required("CW_PROBE_REDIS_PORT")), 3000)) {
            String password = System.getenv("CW_PROBE_REDIS_PASSWORD");
            if (password != null && !password.isBlank()) redis.auth(password);
            String revision = prefix + ":revision";
            String oldKey = prefix + ":1";
            String newKey = prefix + ":2";
            try {
                redis.setex(revision, 60, "1");
                local.put(oldKey, "old");
                redis.setex(newKey, 60, "current");
                redis.setex(revision, 60, "2");
                String conditionalFill = """
                        if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
                        redis.call('SET', KEYS[2], ARGV[2], 'EX', 60)
                        return 1
                        """;
                assertEquals(0L, redis.eval(conditionalFill, List.of(revision, oldKey), List.of("1", "late")));
                assertNull(redis.get(oldKey));
                assertEquals("current", local.get(prefix + ":" + redis.get(revision), redis::get));
            } finally {
                redis.del(revision, oldKey, newKey);
            }
        }
    }

    @Test
    @Timeout(40)
    void roundTripThroughBrokerUsingDiscoveredQueue() throws Exception {
        String nameserver = required("CW_PROBE_NAMESERVER");
        String id = UUID.randomUUID().toString();
        var sender = new DefaultMQProducer("cw86_sender");
        sender.setNamesrvAddr(nameserver);
        sender.setInstanceName("publisher-" + id);
        sender.setRetryTimesWhenSendFailed(0);
        var reader = new DefaultLitePullConsumer("cw86_reader");
        reader.setNamesrvAddr(nameserver);
        reader.setInstanceName("reader-" + id);
        reader.setAutoCommit(false);
        try {
            sender.start();
            byte[] bytes = ("INGEST|" + id).getBytes(StandardCharsets.UTF_8);
            var result = sender.send(new Message("CW86_PROBE", "INGEST", id, bytes), 6000);
            assertEquals(SendStatus.SEND_OK, result.getSendStatus());
            var queue = result.getMessageQueue();
            reader.assign(List.of(queue));
            reader.start();
            reader.seek(queue, result.getQueueOffset());
            long deadline = System.nanoTime() + 15_000_000_000L;
            while (System.nanoTime() < deadline) {
                for (var message : reader.poll(1000)) {
                    if (id.equals(message.getKeys())) {
                        assertEquals(result.getQueueOffset(), message.getQueueOffset());
                        assertArrayEquals(bytes, message.getBody());
                        return;
                    }
                }
            }
            fail("The published synthetic message was not observed");
        } finally {
            reader.shutdown();
            sender.shutdown();
        }
    }
}
