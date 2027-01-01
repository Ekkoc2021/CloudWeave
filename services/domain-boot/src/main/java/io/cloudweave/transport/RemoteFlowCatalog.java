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
public final class RemoteFlowCatalog implements FlowCatalogPort {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 30000, url = "${cw.rpc.studio:}")
    private io.cloudweave.domain.v1.StudioCapabilities stub;
    private final Channel channel;

    public RemoteFlowCatalog(Channel channel) { this.channel = channel; }

    @Override
    public Plan resolve(Actor actor, String ref) {
        var command = new StudioCapabilitiesWire.FlowRequest(Subject.of(actor), ref);
        return channel.read(stub.flow(channel.request("studio.flow", command)), Plan.class);
    }

    @Override
    public void checkReviewObjects(Actor actor, Plan plan, Map<String,String> input, List<String> visited) {
        var command = new StudioCapabilitiesWire.ReviewObjectsRequest(Subject.of(actor), plan, input, visited);
        channel.read(stub.reviewObjects(channel.request("studio.reviewObjects", command)), Boolean.class);
    }
}
