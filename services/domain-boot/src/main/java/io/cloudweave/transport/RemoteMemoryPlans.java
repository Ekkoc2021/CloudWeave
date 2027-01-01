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
@org.springframework.boot.autoconfigure.condition.ConditionalOnExpression("'${cw.domain}' == 'studio'")
public final class RemoteMemoryPlans implements MemoryPlansPort {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 30000, url = "${cw.rpc.runtime:}")
    private io.cloudweave.domain.v1.RuntimeCapabilities stub;
    private final Channel channel;

    public RemoteMemoryPlans(Channel channel) { this.channel = channel; }

    @Override
    public MemoryProfile resolve(Actor actor, AgentSpec spec) {
        var command = new RuntimeCapabilitiesWire.MemoryRequest(Subject.of(actor), spec);
        return channel.read(stub.memory(channel.request("runtime.memory", command)), MemoryProfile.class);
    }
}
