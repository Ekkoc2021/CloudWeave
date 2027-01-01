package io.cloudweave.transport;

import io.cloudweave.catalog.*;
import io.cloudweave.context.*;
import io.cloudweave.governance.*;
import io.cloudweave.knowledge.*;
import io.cloudweave.production.*;
import io.cloudweave.registry.RegistryPort;
import io.cloudweave.skill.Compaction;
import io.cloudweave.workflow.*;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.Identities;
import io.cloudweave.transport.*;
import java.util.*;

@org.springframework.stereotype.Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnExpression("'${cw.domain}' == 'runtime' or '${cw.domain}' == 'tool' or '${cw.domain}' == 'evaluation' or '${cw.domain}' == 'model' or '${cw.domain}' == 'knowledge'")
public final class RemoteProjectRules implements ProjectRulesPort {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 30000, url = "${cw.rpc.studio:}")
    private io.cloudweave.domain.v1.StudioCapabilities stub;
    private final Channel channel;
    private final org.springframework.jdbc.core.JdbcTemplate db;

    public RemoteProjectRules(Channel channel, org.springframework.jdbc.core.JdbcTemplate db) {
        this.channel = channel;
        this.db = db;
    }

    // Advisory locks belong to the local connection and transaction.
    public long lock(String project) { return local("cw.project." + project); }
    public long billingLock(String project) { return local("cw.billing." + project); }

    private long local(String key) {
        long start = System.nanoTime();
        db.query("select pg_advisory_xact_lock(hashtextextended(?,0))", rs -> {}, key);
        return (System.nanoTime() - start) / 1000;
    }

    @Override
    public Version current(String project) {
        var command = new StudioCapabilitiesWire.RulesRequest(project);
        return channel.read(stub.rules(channel.request("studio.rules", command)), Version.class);
    }

    @Override
    public Version update(Actor actor, RegistryPort.Change<Quota> change) {
        var command = new StudioCapabilitiesWire.QuotaRequest(Subject.of(actor), change);
        return channel.read(stub.quota(channel.request("studio.quota", command)), Version.class);
    }
}
