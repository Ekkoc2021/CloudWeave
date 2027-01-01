package io.cloudweave.identity;

import io.cloudweave.domain.v1.Library;
import io.cloudweave.domain.v1.Releases;
import io.cloudweave.transport.Channel;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.stereotype.Component;
import java.util.Map;

@Component
final class GrantTargets implements GrantCatalog, GrantDocuments {
    @DubboReference(protocol = "tri", scope = "remote", cluster = "failfast", check = false,
            retries = 0, timeout = 6000, url = "${cw.rpc.studio:}")
    private Releases releases;
    @DubboReference(protocol = "tri", scope = "remote", cluster = "failfast", check = false,
            retries = 0, timeout = 6000, url = "${cw.rpc.knowledge:}")
    private Library library;
    private final Channel channel;

    GrantTargets(Channel channel) {
        this.channel = channel;
    }

    @Override
    public Batch published(Request request) {
        if (request.keys().isEmpty()) return new Batch(Map.of());
        return channel.read(releases.published(channel.request("studio.published", request)), Batch.class);
    }

    @Override
    public boolean available(Request request) {
        if (request.keys().isEmpty()) return true;
        return channel.read(library.documents(channel.request("knowledge.documents", request)), Boolean.class);
    }
}
