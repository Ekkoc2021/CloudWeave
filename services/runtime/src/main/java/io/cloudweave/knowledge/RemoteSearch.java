package io.cloudweave.knowledge;

import io.cloudweave.identity.Actor;
import io.cloudweave.transport.*;
import org.springframework.stereotype.Component;
import java.util.*;
import java.util.function.Consumer;

@Component
public class RemoteSearch implements RetrievalEnginePort {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 90000, url = "${cw.rpc.knowledge:}")
    private io.cloudweave.domain.v1.Library libraryStub;
    private final Channel channel;

    public RemoteSearch(Channel channel) { this.channel = channel; }

    @Override
    public List<KnowledgePort.Source> prepare(Actor actor, String base, String ref, String query, int topK,
            boolean fallback, Consumer<String> notify, UUID run, io.cloudweave.production.LaunchPolicy.Evidence limits) {
        return prepare(actor, base, ref, query, topK, fallback, notify, run, limits, false);
    }

    @Override
    public List<KnowledgePort.Source> prepare(Actor actor, String base, String ref, String query, int topK,
            boolean fallback, Consumer<String> notify, UUID run, io.cloudweave.production.LaunchPolicy.Evidence limits,
            boolean assessment) {
        var request = new Messages.Search(Subject.of(actor), base, ref, query, topK, fallback, run, limits, assessment);
        var result = channel.read(libraryStub.search(channel.request("knowledge.search", request)), SearchResult.class);
        result.notices().forEach(notify);
        return result.page();
    }

    @org.springframework.beans.factory.annotation.Autowired
    private SearchCheck plans;

    public void validate(Actor actor, io.cloudweave.catalog.AgentSpec spec) {
        plans.check(actor, spec);
    }
}
