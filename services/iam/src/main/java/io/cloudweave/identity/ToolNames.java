package io.cloudweave.identity;

import io.cloudweave.catalog.Delegate;
import io.cloudweave.transport.*;
import org.springframework.stereotype.Component;
import java.util.HashSet;
import java.util.Set;

@Component
public class ToolNames implements GrantTools {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 6000, url = "${cw.rpc.tool:}")
    private io.cloudweave.domain.v1.Tools toolsStub;
    private final Channel channel;

    public ToolNames(Channel channel) { this.channel = channel; }

    @Override
    public Set<String> allowed(Actor actor) {
        var request = channel.request("tool.parameters", actor.project());
        var names = new HashSet<>(ISOLATED);
        names.add("current_date");
        names.add(Delegate.TOOL);
        names.addAll(channel.read(toolsStub.parameters(request), Messages.Parameters.class).values().keySet());
        return Set.copyOf(names);
    }
}
