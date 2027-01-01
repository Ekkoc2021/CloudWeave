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
@org.springframework.boot.autoconfigure.condition.ConditionalOnExpression("'${cw.domain}' == 'studio' or '${cw.domain}' == 'tool' or '${cw.domain}' == 'knowledge'")
public final class RemoteGuard implements GuardPort {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 30000, url = "${cw.rpc.runtime:}")
    private io.cloudweave.domain.v1.RuntimeCapabilities stub;
    private final Channel channel;

    public RemoteGuard(Channel channel) { this.channel = channel; }

    @Override
    public Version current(String project) {
        var command = new RuntimeCapabilitiesWire.GuardRequest(project);
        return channel.read(stub.guard(channel.request("runtime.guard", command)), Version.class);
    }

    @Override
    public void check(Actor actor, String text, Map<String,String> fields) {
        var command = new RuntimeCapabilitiesWire.CheckTextRequest(Subject.of(actor), text, fields);
        channel.read(stub.checkText(channel.request("runtime.checkText", command)), Boolean.class);
    }
}
