package io.cloudweave.model;

import io.cloudweave.identity.Actor;
import io.cloudweave.transport.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnExpression("'${cw.domain}' != 'model'")
public class ModelClient implements ModelDirectory.Remote, ModelClientFactory {
    @Override
    public ModelPort create(ModelProfile profile, ProviderSettings.Backend backend) {
        throw new IllegalStateException("Provider clients must be created by Model");
    }

    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 110000, url = "${cw.rpc.model:}")
    private io.cloudweave.domain.v1.Models modelsStub;

    private final Channel channel;

    public ModelClient(Channel channel) { this.channel = channel; }

    @Override
    public ModelDirectory.Target connect(Actor actor, String ref, ModelProfile.Kind kind) {
        var lookup = new Messages.Model(Subject.of(actor), ref, kind);
        var profile = channel.read(modelsStub.resolve(channel.request("model.resolve", lookup)), ModelProfile.class);
        return new ModelDirectory.Target(profile, RemoteModel.create(modelsStub, channel, actor, ref, profile));
    }
}
