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
@org.springframework.boot.autoconfigure.condition.ConditionalOnExpression("'${cw.domain}' == 'runtime' or '${cw.domain}' == 'tool'")
public final class RemoteRollouts implements RolloutsPort {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 30000, url = "${cw.rpc.studio:}")
    private io.cloudweave.domain.v1.StudioCapabilities stub;
    private final Channel channel;

    public RemoteRollouts(Channel channel) { this.channel = channel; }

    @Override
    public Route choose(Actor actor, String key, UUID active) {
        var command = new StudioCapabilitiesWire.ChooseRequest(Subject.of(actor), key, active);
        return channel.read(stub.choose(channel.request("studio.choose", command)), Route.class);
    }
}
