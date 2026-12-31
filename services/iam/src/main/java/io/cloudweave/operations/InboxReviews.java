package io.cloudweave.operations;

import io.cloudweave.identity.Actor;
import io.cloudweave.identity.MemberProfile;
import io.cloudweave.transport.*;
import org.springframework.stereotype.Component;

import java.util.*;

@Component
public class InboxReviews implements TaskNotices.Reviews {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 6000, url = "${cw.rpc.tool:}")
    private io.cloudweave.domain.v1.Tools toolsStub;
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 6000, url = "${cw.rpc.runtime:}")
    private io.cloudweave.domain.v1.Runs runsStub;

    private final Channel channel;

    public InboxReviews(Channel channel) { this.channel = channel; }

    @Override
    public Set<String> pending(Actor actor) {
        var refs = new HashSet<String>();
        var subject = Subject.of(actor);
        if (actor.admin() || actor.role() == MemberProfile.Role.REVIEWER) {
            var reply = toolsStub.pending(channel.request("tool.pending", subject));
            channel.read(reply, Messages.Pending.class).ids().forEach(id -> refs.add("TOOL:" + id));
        }
        if (actor.admin()) {
            var reply = runsStub.pending(channel.request("runtime.pending", subject));
            channel.read(reply, Messages.Pending.class).ids().forEach(id -> refs.add("FLOW:" + id));
        }
        return refs;
    }

    @Override
    public boolean eligible(String type, String project, String username, UUID task, boolean expired) {
        var query = new Messages.Notice(project, username, task, expired);
        var reply = switch (type) {
            case "TOOL" -> toolsStub.eligible(channel.request("tool.eligible", query));
            case "FLOW" -> runsStub.eligible(channel.request("runtime.eligible", query));
            default -> throw new IllegalArgumentException("Unknown review type");
        };
        return channel.read(reply, Boolean.class);
    }
}
