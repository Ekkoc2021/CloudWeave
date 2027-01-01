package io.cloudweave.tool;

import io.cloudweave.domain.v1.ToolPolicies;
import io.cloudweave.transport.Channel;
import io.cloudweave.workflow.TicketPort;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.stereotype.Component;
import java.util.UUID;

@Component
final class RemoteTickets implements TicketPort {
    @DubboReference(protocol = "tri", scope = "remote", cluster = "failfast", retries = 0,
            check = false, timeout = 9000, url = "${cw.rpc.tool:}")
    private ToolPolicies tool;

    private final Channel channel;

    RemoteTickets(Channel channel) {
        this.channel = channel;
    }

    @Override
    public String endpoint(String project) {
        return channel.read(tool.ticketDestination(channel.request("tool.ticketDestination", project)), String.class);
    }

    @Override
    public Outcome request(String project, UUID id, String ticket, long version, Method method) {
        return requestAt(endpoint(project), project, id, ticket, version, method);
    }

    @Override
    public Outcome requestAt(String destination, String project, UUID id, String ticket, long version, Method method) {
        var cmd = new ToolMessages.Ticket(project, id, ticket, version, method, destination);
        return channel.read(tool.ticketRequest(channel.request("tool.ticketRequest", cmd)), Outcome.class);
    }
}
