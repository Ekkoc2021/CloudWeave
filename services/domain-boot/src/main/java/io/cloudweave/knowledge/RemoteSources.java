package io.cloudweave.knowledge;

import io.cloudweave.identity.Actor;
import io.cloudweave.transport.*;
import org.springframework.stereotype.Component;
import java.util.*;


@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnExpression(
        "'${cw.domain}' matches 'evaluation|runtime'")
public class RemoteSources implements KnowledgePort {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 90000, url = "${cw.rpc.knowledge:}")
    private io.cloudweave.domain.v1.Library libraryStub;
    private final Channel channel;

    public RemoteSources(Channel channel) { this.channel = channel; }

    @Override
    public KnowledgePort.Source source(Actor actor, UUID id) {
        var query = new Messages.Source(Subject.of(actor), id);
        return channel.read(libraryStub.source(channel.request("knowledge.source", query)), KnowledgePort.Source.class);
    }
}
