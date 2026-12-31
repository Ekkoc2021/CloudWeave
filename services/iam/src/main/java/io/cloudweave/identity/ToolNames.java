package io.cloudweave.identity;

import io.cloudweave.tool.ToolCatalog;
import io.cloudweave.transport.*;
import org.springframework.stereotype.Component;
import java.util.Map;

@Component
public class ToolNames implements ToolCatalog.Directory {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 6000, url = "${cw.rpc.tool:}")
    private io.cloudweave.domain.v1.Tools toolsStub;
    private final Channel channel;

    public ToolNames(Channel channel) { this.channel = channel; }

    @Override
    public Map<String, String> parameters(Actor actor) {
        var request = channel.request("tool.parameters", actor.project());
        return channel.read(toolsStub.parameters(request), Messages.Parameters.class).values();
    }
}
