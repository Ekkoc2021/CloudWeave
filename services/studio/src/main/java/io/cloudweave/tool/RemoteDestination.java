package io.cloudweave.tool;

import io.cloudweave.domain.v1.ToolPolicies;
import io.cloudweave.transport.Channel;
import io.cloudweave.workflow.TicketDestination;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.stereotype.Component;

@Component
final class RemoteDestination implements TicketDestination {
    @DubboReference(protocol = "tri", scope = "remote", cluster = "failfast", retries = 0,
            check = false, timeout = 9000, url = "${cw.rpc.tool:}")
    private ToolPolicies tool;

    private final Channel channel;

    RemoteDestination(Channel channel) {
        this.channel = channel;
    }

    @Override
    public String endpoint(String project) {
        return channel.read(tool.ticketDestination(channel.request("tool.ticketDestination", project)), String.class);
    }
}
