package io.cloudweave.transport;

import io.cloudweave.catalog.*;
import io.cloudweave.context.*;
import io.cloudweave.governance.*;
import io.cloudweave.knowledge.*;
import io.cloudweave.production.*;
import io.cloudweave.registry.RegistryPort;
import io.cloudweave.skill.Compaction;
import io.cloudweave.workflow.*;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.Identities;
import io.cloudweave.transport.*;
import java.util.*;

@org.springframework.stereotype.Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnExpression("'${cw.domain}' == 'runtime' or '${cw.domain}' == 'tool' or '${cw.domain}' == 'knowledge'")
public final class RemoteLaunchRules implements LaunchRulesPort {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 30000, url = "${cw.rpc.studio:}")
    private io.cloudweave.domain.v1.StudioCapabilities stub;
    private final Channel channel;

    public RemoteLaunchRules(Channel channel) { this.channel = channel; }

    @Override
    public Version current(String project) {
        var command = new StudioCapabilitiesWire.LaunchRequest(project);
        return channel.read(stub.launch(channel.request("studio.launch", command)), Version.class);
    }
}
