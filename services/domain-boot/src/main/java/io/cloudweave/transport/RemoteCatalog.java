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
@org.springframework.boot.autoconfigure.condition.ConditionalOnExpression("'${cw.domain}' == 'runtime' or '${cw.domain}' == 'evaluation' or '${cw.domain}' == 'tool'")
public final class RemoteCatalog implements CatalogPort {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 30000, url = "${cw.rpc.studio:}")
    private io.cloudweave.domain.v1.StudioCapabilities stub;
    private final Channel channel;

    public RemoteCatalog(Channel channel) { this.channel = channel; }

    @Override
    public Draft draft(Actor actor, String key) {
        var command = new StudioCapabilitiesWire.DraftRequest(Subject.of(actor), key);
        return channel.read(stub.draft(channel.request("studio.draft", command)), Draft.class);
    }

    @Override
    public Release stage(Actor actor, String key, long expected) {
        var command = new StudioCapabilitiesWire.StageRequest(Subject.of(actor), key, expected);
        return channel.read(stub.stage(channel.request("studio.stage", command)), Release.class);
    }

    @Override
    public Published availableVersion(Actor actor, String key, UUID id) {
        var command = new StudioCapabilitiesWire.AvailableVersionRequest(Subject.of(actor), key, id);
        return channel.read(stub.availableVersion(channel.request("studio.availableVersion", command)), Published.class);
    }

    @Override
    public Published version(Actor actor, String key, UUID id) {
        var command = new StudioCapabilitiesWire.ReleaseVersionRequest(Subject.of(actor), key, id);
        return channel.read(stub.releaseVersion(channel.request("studio.releaseVersion", command)), Published.class);
    }

    @Override
    public void validateDelegate(Actor actor, String parent, AgentSpec spec) {
        var command = new StudioCapabilitiesWire.ValidateDelegateRequest(Subject.of(actor), parent, spec);
        channel.read(stub.validateDelegate(channel.request("studio.validateDelegate", command)), Boolean.class);
    }
}
