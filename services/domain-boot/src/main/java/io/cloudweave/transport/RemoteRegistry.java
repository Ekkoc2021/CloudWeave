package io.cloudweave.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.cloudweave.identity.Actor;
import io.cloudweave.registry.RegistryPort;
import org.springframework.stereotype.Component;
import java.util.*;

@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnExpression(
        "'${cw.domain}' matches 'runtime|model|knowledge|evaluation'")
public final class RemoteRegistry implements RegistryPort {
    public record Lookup(Subject caller, Kind kind, String ref, List<String> refs) {}
    public record Mutation(Subject caller, Kind kind, String key, Change<JsonNode> change) {}
    public record Scope(String project) {}

    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 10000, url = "${cw.rpc.studio:}")
    private io.cloudweave.domain.v1.Resources stub;
    private final Channel channel;
    private final ObjectMapper mapper;

    public RemoteRegistry(Channel channel, ObjectMapper mapper) {
        this.channel = channel;
        this.mapper = mapper;
    }

    public UUID epoch(String project) {
        return channel.read(stub.epoch(channel.request("studio.epoch", new Scope(project))), UUID.class);
    }

    public <T> Item<T> head(String project, Kind kind, Class<T> type) {
        if (kind != Kind.GUARD) throw io.cloudweave.common.Fault.forbidden();
        return item(channel.read(stub.guardHead(channel.request("studio.guardHead", new Scope(project))),
                JsonNode.class), type);
    }

    public <T> Item<T> save(Actor actor, Kind kind, String key, Change<T> change, Class<T> type) {
        var request = new Mutation(Subject.of(actor), kind, key, new Change<>(change.expectedRevision(),
                change.enabled(), mapper.valueToTree(change.config())));
        return item(channel.read(stub.save(channel.request("studio.save", request)), JsonNode.class), type);
    }

    public <T> List<Item<T>> list(Actor actor, Kind kind, Class<T> type) {
        var lookup = new Lookup(Subject.of(actor), kind, null, null);
        var list = channel.read(stub.listItems(channel.request("studio.items", lookup)), JsonNode[].class);
        return Arrays.stream(list).map(row -> item(row, type)).toList();
    }

    public <T> T resolve(Actor actor, Kind kind, String ref, Class<T> type) {
        var lookup = new Lookup(Subject.of(actor), kind, ref, null);
        return channel.read(stub.find(channel.request("studio.find", lookup)), type);
    }

    public <T> Map<String, T> resolveAll(Actor actor, Kind kind, List<String> refs, Class<T> type) {
        var lookup = new Lookup(Subject.of(actor), kind, null, refs);
        var rows = channel.read(stub.batch(channel.request("studio.batch", lookup)), JsonNode.class);
        Map<String, T> result = new LinkedHashMap<>();
        rows.fields().forEachRemaining(entry -> result.put(entry.getKey(), mapper.convertValue(entry.getValue(), type)));
        return result;
    }

    private <T> Item<T> item(JsonNode node, Class<T> type) {
        return mapper.convertValue(node, mapper.getTypeFactory().constructParametricType(Item.class, type));
    }
}
