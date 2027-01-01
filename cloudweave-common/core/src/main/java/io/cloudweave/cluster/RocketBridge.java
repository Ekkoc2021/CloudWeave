package io.cloudweave.cluster;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.*;

@Component
@ConditionalOnProperty(name = "cw.rocket.enabled", havingValue = "true")
@org.springframework.boot.autoconfigure.condition.ConditionalOnExpression(
        "'${cw.domain:server}' == 'server' or '${cw.domain:server}' == 'knowledge' or '${cw.domain:server}' == 'evaluation'")
@RunsOn(NodeRoles.Role.OPERATIONS)
final class RocketBridge {
    private final JobOutbox outbox;
    private final RocketSettings config;
    private final NodeRoles nodes;
    private final ApplicationEventPublisher events;
    private final MeterRegistry meters;
    private final List<DefaultMQPushConsumer> consumers = new ArrayList<>();
    private volatile DefaultMQProducer producer;
    private boolean started;

    RocketBridge(JobOutbox outbox, RocketSettings config, NodeRoles nodes,
                 ApplicationEventPublisher events, MeterRegistry meters) {
        this.outbox = outbox;
        this.config = config;
        this.nodes = nodes;
        this.events = events;
        this.meters = meters;
    }

    @EventListener(ContextRefreshedEvent.class)
    synchronized void start() throws Exception {
        if (started) return;
        started = true;
        if (nodes.has(NodeRoles.Role.INGEST)) subscribe(JobSignal.Kind.INGEST);
        if (nodes.has(NodeRoles.Role.EVAL)) subscribe(JobSignal.Kind.EVAL);
        if (nodes.has(NodeRoles.Role.OPERATIONS)) {
            var sender = new DefaultMQProducer(config.prefix() + "-relay");
            sender.setNamesrvAddr(config.nameserver());
            sender.setUseTLS(config.tls());
            sender.setInstanceName(UUID.randomUUID().toString());
            sender.setRetryTimesWhenSendFailed(0);
            sender.setSendMsgTimeout(1500);
            sender.start();
            producer = sender;
        }
    }

    private void subscribe(JobSignal.Kind kind) throws Exception {
        String topic = config.topic(kind);
        var receiver = new DefaultMQPushConsumer(topic + "-workers");
        receiver.setNamesrvAddr(config.nameserver());
        receiver.setUseTLS(config.tls());
        receiver.setInstanceName(UUID.randomUUID().toString());
        receiver.setConsumeThreadMin(1);
        receiver.setConsumeThreadMax(2);
        receiver.setMaxReconsumeTimes(4);
        receiver.setConsumeFromWhere(org.apache.rocketmq.common.consumer.ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        receiver.setConsumeMessageBatchMaxSize(1);
        receiver.subscribe(topic, "*");
        receiver.registerMessageListener((MessageListenerConcurrently) (messages, context) -> {
            try {
                for (var message : messages) {
                    if (message.getBody().length != 36) throw new IllegalArgumentException();
                    UUID id = UUID.fromString(new String(message.getBody(), StandardCharsets.US_ASCII));
                    var signal = new JobSignal(id, kind);
                    if (outbox.receive(signal)) {
                        try {
                            events.publishEvent(signal);
                        } catch (RuntimeException failure) {
                            outbox.release(signal);
                            throw failure;
                        }
                        count("received");
                    } else count("ignored");
                }
                return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
            } catch (RuntimeException failure) {
                count("receive_error");
                return ConsumeConcurrentlyStatus.RECONSUME_LATER;
            }
        });
        receiver.start();
        consumers.add(receiver);
    }

    @Scheduled(fixedDelayString = "${cw.rocket.poll-ms:500}")
    void relay() {
        var sender = producer;
        if (sender == null) return;
        for (int i = 0; i < config.batch(); i++) {
            var next = outbox.claim();
            if (next.isEmpty()) break;
            var delivery = next.get();
            String id = delivery.signal().id().toString();
            try {
                var message = new Message(config.topic(delivery.signal().kind()), "READY", id,
                        id.getBytes(StandardCharsets.US_ASCII));
                var status = sender.send(message).getSendStatus();
                if (status != SendStatus.SEND_OK) {
                    outbox.failed(delivery, status.name());
                    count("retry");
                    break;
                }
                outbox.sent(delivery);
                count("sent");
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return; // Lease will expire.
            } catch (Exception unavailable) {
                outbox.failed(delivery, unavailable.getClass().getSimpleName());
                count("retry");
                break;
            }
        }
    }

    @Scheduled(fixedDelay = 60000, initialDelay = 60000)
    void cleanup() { outbox.purge(); }

    private void count(String outcome) {
        meters.counter("cw.rocket.delivery", "outcome", outcome).increment();
    }

    @PreDestroy
    void close() {
        consumers.forEach(DefaultMQPushConsumer::shutdown);
        if (producer != null) producer.shutdown();
    }
}
