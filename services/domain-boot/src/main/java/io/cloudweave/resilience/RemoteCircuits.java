package io.cloudweave.resilience;

import io.cloudweave.domain.v1.Circuits;
import io.cloudweave.transport.*;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.stereotype.Component;

import java.util.*;

@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnExpression(
        "'${cw.domain}' == 'runtime' or '${cw.domain}' == 'tool'")
final class RemoteCircuits implements CircuitPort {
    @DubboReference(protocol = "tri", scope = "remote", cluster = "failfast", retries = 0,
            check = false, timeout = 10000, url = "${cw.rpc.model:}")
    private Circuits stub;

    private final Channel channel;

    RemoteCircuits(Channel channel) {
        this.channel = channel;
    }

    @Override
    public Optional<Permit> acquire(Key key) {
        var lease = channel.read(stub.acquire(channel.request("model.acquire", key)), Lease.class);
        return Optional.ofNullable(lease.permit());
    }

    @Override
    public void abandon(Permit permit) {
        if (permit.probe()) channel.read(stub.abandon(channel.request("model.abandon", permit)), Boolean.class);
    }

    @Override
    public void finish(Permit permit, boolean failed, int threshold, int cooldownSeconds) {
        var end = new Completion(permit, failed, threshold, cooldownSeconds);
        channel.read(stub.finish(channel.request("model.finish", end)), Boolean.class);
    }

    @Override
    public List<State> list(String project) {
        return List.of(channel.read(stub.states(channel.request("model.states", project)), State[].class));
    }
}
