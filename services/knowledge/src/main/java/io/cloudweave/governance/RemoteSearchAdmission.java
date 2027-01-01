package io.cloudweave.governance;

import io.cloudweave.domain.v1.AdmissionControl;
import io.cloudweave.transport.*;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.stereotype.Component;
import io.cloudweave.identity.Actor;

import java.util.*;

@Component
final class RemoteSearchAdmission implements SearchAdmission {
    @DubboReference(protocol = "tri", scope = "remote", cluster = "failfast", retries = 0,
            check = false, timeout = 10000, url = "${cw.rpc.runtime:}")
    private AdmissionControl stub;

    private final Channel channel;

    RemoteSearchAdmission(Channel channel) {
        this.channel = channel;
    }

    @Override
    public UUID acquire(Actor actor) {
        return channel.read(stub.acquire(channel.request("runtime.searchAcquire", Subject.of(actor))), UUID.class);
    }

    @Override
    public void release(Actor actor, UUID lease) {
        var end = new GovernanceWire.Access(Subject.of(actor), lease);
        channel.read(stub.release(channel.request("runtime.searchRelease", end)), Boolean.class);
    }
}
