package io.cloudweave.resilience;

import io.cloudweave.domain.v1.AdmissionControl;
import io.cloudweave.transport.*;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.stereotype.Component;
import io.cloudweave.identity.Actor;

import java.util.*;

@Component
final class RemoteAttempts implements AttemptLog {
    @DubboReference(protocol = "tri", scope = "remote", cluster = "failfast", retries = 0,
            check = false, timeout = 10000, url = "${cw.rpc.runtime:}")
    private AdmissionControl stub;

    private final Channel channel;

    RemoteAttempts(Channel channel) {
        this.channel = channel;
    }

    @Override
    public List<Entry> recent(Actor actor, UUID runId) {
        actor.manage();
        var subject = new GovernanceWire.Access(Subject.of(actor), runId);
        return List.of(channel.read(stub.attempts(channel.request("runtime.attempts", subject)), Entry[].class));
    }
}
