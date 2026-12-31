package io.cloudweave.tool;

import com.fasterxml.jackson.databind.JsonNode;
import io.cloudweave.transport.*;
import org.springframework.stereotype.Component;
import java.util.UUID;

@Component
public class RemoteTools implements ToolCatalog.InvocationPort {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 60000, url = "${cw.rpc.tool:}")
    private io.cloudweave.domain.v1.Tools toolsStub;

    private final Channel channel;

    public RemoteTools(Channel channel) { this.channel = channel; }

    @Override
    public String invoke(UUID run, String name, JsonNode args) {
        var request = new Messages.Invoke(run, name, args);
        return channel.read(toolsStub.invoke(channel.request("tool.invoke", request)), String.class);
    }
}
