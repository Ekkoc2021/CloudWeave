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
@org.springframework.boot.autoconfigure.condition.ConditionalOnExpression("'${cw.domain}' == 'knowledge'")
public final class RemoteCitationHistory implements CitationHistory {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 30000, url = "${cw.rpc.runtime:}")
    private io.cloudweave.domain.v1.RuntimeCapabilities stub;
    private final Channel channel;

    public RemoteCitationHistory(Channel channel) { this.channel = channel; }

    @Override
    public boolean cited(Actor actor, UUID id) {
        var command = new RuntimeCapabilitiesWire.CitedRequest(Subject.of(actor), id);
        return channel.read(stub.cited(channel.request("runtime.cited", command)), Boolean.class);
    }
}
