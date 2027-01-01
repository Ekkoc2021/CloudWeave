package io.cloudweave.model;

import io.cloudweave.identity.Actor;
import io.cloudweave.transport.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnExpression("'${cw.domain}' != 'model'")
public class ModelClient implements ModelDirectoryPort {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 110000, url = "${cw.rpc.model:}")
    private io.cloudweave.domain.v1.Models modelsStub;

    private final Channel channel;

    public ModelClient(Channel channel) { this.channel = channel; }

    @Override
    public ModelDirectoryPort.Target target(Actor actor, String ref, ModelProfile.Kind kind) {
        var lookup = new Messages.Model(Subject.of(actor), ref, kind);
        var profile = channel.read(modelsStub.resolve(channel.request("model.resolve", lookup)), ModelProfile.class);
        return new ModelDirectoryPort.Target(profile, RemoteModel.create(modelsStub, channel, actor, ref, profile));
    }
}
