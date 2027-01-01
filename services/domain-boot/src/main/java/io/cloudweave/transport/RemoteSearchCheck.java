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
@org.springframework.boot.autoconfigure.condition.ConditionalOnExpression("'${cw.domain}' == 'runtime'")
public final class RemoteSearchCheck implements SearchCheck {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 30000, url = "${cw.rpc.knowledge:}")
    private io.cloudweave.domain.v1.KnowledgeCapabilities stub;
    private final Channel channel;

    public RemoteSearchCheck(Channel channel) { this.channel = channel; }

    @Override
    public void check(Actor actor, AgentSpec spec) {
        var command = new KnowledgeCapabilitiesWire.ValidateSearchRequest(Subject.of(actor), spec);
        channel.read(stub.validateSearch(channel.request("knowledge.validateSearch", command)), Boolean.class);
    }
}
