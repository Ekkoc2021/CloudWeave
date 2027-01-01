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
@org.springframework.boot.autoconfigure.condition.ConditionalOnExpression("'${cw.domain}' == 'runtime' or '${cw.domain}' == 'studio'")
public final class RemoteRetrievalPlans implements RetrievalPlansPort {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 30000, url = "${cw.rpc.knowledge:}")
    private io.cloudweave.domain.v1.KnowledgeCapabilities stub;
    private final Channel channel;

    public RemoteRetrievalPlans(Channel channel) { this.channel = channel; }

    @Override
    public RetrievalProfile resolve(Actor actor, String ref, String base, int topK) {
        var command = new KnowledgeCapabilitiesWire.RetrievalRequest(Subject.of(actor), ref, base, topK);
        return channel.read(stub.retrieval(channel.request("knowledge.retrieval", command)), RetrievalProfile.class);
    }

    @Override
    public void verify(Actor actor, AgentSpec spec) {
        var command = new KnowledgeCapabilitiesWire.VerifyRetrievalRequest(Subject.of(actor), spec);
        channel.read(stub.verifyRetrieval(channel.request("knowledge.verifyRetrieval", command)), Boolean.class);
    }
}
