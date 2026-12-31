package io.cloudweave.knowledge;

import io.cloudweave.identity.Actor;
import io.cloudweave.transport.*;
import org.springframework.stereotype.Component;
import java.util.*;
import java.util.function.Consumer;

@Component
public class RemoteSearch implements RetrievalEngine.Remote, Knowledge.SourceLookup {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 90000, url = "${cw.rpc.knowledge:}")
    private io.cloudweave.domain.v1.Library libraryStub;
    private final Channel channel;

    public RemoteSearch(Channel channel) { this.channel = channel; }

    @Override
    public Knowledge.Source source(Actor actor, UUID id) {
        var query = new Messages.Source(Subject.of(actor), id);
        return channel.read(libraryStub.source(channel.request("knowledge.source", query)), Knowledge.Source.class);
    }

    @Override
    public RetrievalEngine.Page search(Actor actor, String base, String ref, String query, int topK,
            boolean fallback, Consumer<String> notify, UUID run) {
        var request = new Messages.Search(Subject.of(actor), base, ref, query, topK, fallback, run);
        var result = channel.read(libraryStub.search(channel.request("knowledge.search", request)), SearchResult.class);
        result.notices().forEach(notify);
        return result.page();
    }
}
