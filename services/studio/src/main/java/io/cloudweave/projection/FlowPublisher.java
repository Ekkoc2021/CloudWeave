package io.cloudweave.projection;

import io.cloudweave.transport.Channel;
import io.cloudweave.transport.Delivery;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
public class FlowPublisher implements Delivery.Handler<Visibility.Flow> {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 30000, url = "${cw.rpc.runtime:}")
    private io.cloudweave.domain.v1.AccessProjection runtime;
    private final Channel channel;
    private final Delivery delivery;

    public FlowPublisher(Channel channel, Delivery delivery) {
        this.channel = channel;
        this.delivery = delivery;
    }

    @EventListener
    public void publish(Visibility.Flow event) {
        delivery.enqueue(topic(), event);
    }

    public String topic() { return "runtime.flowAccess"; }
    public Class<Visibility.Flow> type() { return Visibility.Flow.class; }
    public void send(Visibility.Flow value) {
        channel.read(runtime.flow(channel.request(topic(), value)), Boolean.class);
    }
}
