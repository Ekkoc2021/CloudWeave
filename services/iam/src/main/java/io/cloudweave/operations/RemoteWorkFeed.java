package io.cloudweave.operations;

import io.cloudweave.domain.v1.RuntimeQueue;
import io.cloudweave.domain.v1.ToolQueue;
import io.cloudweave.transport.Channel;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@ConditionalOnProperty(name = "cw.isolated.enabled", havingValue = "true")
final class RemoteWorkFeed implements WorkFeed {
    @DubboReference(protocol = "tri", scope = "remote", cluster = "failfast", check = false,
            retries = 0, timeout = 4000, url = "${cw.rpc.runtime:}")
    private RuntimeQueue runtime;

    @DubboReference(protocol = "tri", scope = "remote", cluster = "failfast", check = false,
            retries = 0, timeout = 4000, url = "${cw.rpc.tool:}")
    private ToolQueue tool;

    private final Channel channel;

    RemoteWorkFeed(Channel channel) {
        this.channel = channel;
    }

    @Override
    public Batch pull(Source source, int limit) {
        return channel.read(switch (source) {
            case RUNTIME -> runtime.pull(channel.request("runtime.inboxPull", limit));
            case TOOL -> tool.pull(channel.request("tool.inboxPull", limit));
        }, Batch.class);
    }

    @Override
    public void ack(Source source, List<Long> ids) {
        if (ids.isEmpty()) return;
        channel.read(switch (source) {
            case RUNTIME -> runtime.ack(channel.request("runtime.inboxAck", ids));
            case TOOL -> tool.ack(channel.request("tool.inboxAck", ids));
        }, Boolean.class);
    }
}
