package io.cloudweave.projection;

import io.cloudweave.transport.Channel;
import io.cloudweave.transport.Delivery;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
public class SourcesPublisher implements Delivery.Handler<Visibility.Sources> {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 30000, url = "${cw.rpc.runtime:}")
    private io.cloudweave.domain.v1.AccessProjection runtime;
    private final Channel channel;
    private final Delivery delivery;

    public SourcesPublisher(Channel channel, Delivery delivery) {
        this.channel = channel;
        this.delivery = delivery;
    }

    @EventListener
    public void publish(Visibility.Sources event) {
        delivery.enqueue(topic(), event);
    }

    public String topic() { return "runtime.sourcesAccess"; }
    public Class<Visibility.Sources> type() { return Visibility.Sources.class; }
    public void send(Visibility.Sources value) {
        channel.read(runtime.sources(channel.request(topic(), value)), Boolean.class);
    }
}
