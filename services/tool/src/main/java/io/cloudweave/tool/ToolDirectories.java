package io.cloudweave.tool;

import io.cloudweave.domain.v1.Releases;
import io.cloudweave.domain.v1.SkillChecks;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.GrantCatalog;
import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.transport.Channel;
import io.cloudweave.transport.Subject;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.stereotype.Component;

@Component
final class ToolDirectories implements GrantCatalog, SkillValidation {
    @DubboReference(protocol = "tri", scope = "remote", cluster = "failfast",
            check = false, retries = 0, timeout = 9000, url = "${cw.rpc.studio:}")
    private Releases studio;
    @DubboReference(protocol = "tri", scope = "remote", cluster = "failfast",
            check = false, retries = 0, timeout = 9000, url = "${cw.rpc.runtime:}")
    private SkillChecks runtime;

    private final Channel channel;

    ToolDirectories(Channel channel) {
        this.channel = channel;
    }

    @Override
    public Batch published(Request request) {
        return channel.read(studio.published(channel.request("studio.published", request)), Batch.class);
    }

    @Override
    public void verify(Actor actor, String key, AgentSpec spec) {
        var request = new ToolMessages.Definition(Subject.of(actor), key, spec);
        channel.read(runtime.check(channel.request("runtime.skillCheck", request)), Boolean.class);
    }
}
