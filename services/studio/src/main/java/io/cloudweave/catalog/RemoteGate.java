package io.cloudweave.catalog;

import io.cloudweave.identity.Actor;
import io.cloudweave.transport.*;
import org.springframework.stereotype.Component;

@Component
public class RemoteGate implements CatalogApi.Gate {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 18000, url = "${cw.rpc.evaluation:}")
    private io.cloudweave.domain.v1.Evaluations evaluationsStub;
    private final Channel channel;

    public RemoteGate(Channel channel) { this.channel = channel; }

    @Override
    public boolean prepare(Actor actor, String key, long revision, Long version) {
        var request = new Messages.Prepare(Subject.of(actor), key, revision, version);
        return channel.read(evaluationsStub.prepare(channel.request("evaluation.prepare", request)), Boolean.class);
    }
}
