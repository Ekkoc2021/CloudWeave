package io.cloudweave.transport;

import io.cloudweave.domain.v1.Runs;
import io.cloudweave.identity.Actor;
import io.cloudweave.runtime.Run;
import io.cloudweave.runtime.RunStorePort;
import io.cloudweave.runtime.ToolRunsPort;
import io.cloudweave.workflow.WorkflowsPort;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.UUID;

/** Remote facade only for callers. Every method has a fixed RPC action and payload type. */
@Component
@ConditionalOnExpression("'${cw.domain}' == 'studio' or '${cw.domain}' == 'evaluation' or '${cw.domain}' == 'tool'")
public class RemoteRuns implements RunStorePort, WorkflowsPort, ToolRunsPort {
    @DubboReference(protocol = "tri", scope = "remote", cluster = "failfast", check = false,
            retries = 0, timeout = 14000, url = "${cw.rpc.runtime:}")
    private Runs runs;

    private final Channel channel;

    public RemoteRuns(Channel channel) {
        this.channel = channel;
    }

    @Override
    public Run require(Actor actor, UUID id) {
        var query = new RunCalls.Item(Subject.of(actor), id);
        return channel.read(runs.require(channel.request("runtime.require", query)), Run.class);
    }

    @Override
    public Run cancel(Actor actor, UUID id) {
        var query = new RunCalls.Item(Subject.of(actor), id);
        return channel.read(runs.cancel(channel.request("runtime.cancel", query)), Run.class);
    }

    @Override
    public Run assess(Actor actor, String key, UUID release, UUID test, String questions) {
        var query = new RunCalls.Assessment(Subject.of(actor), key, release, test, questions);
        return channel.read(runs.assess(channel.request("runtime.assess", query)), Run.class);
    }

    @Override
    public Run evaluate(Actor actor, String key, UUID release, UUID job,
                        int position, Run.Input input, boolean judge) {
        var query = new Messages.Evaluate(Subject.of(actor), key, release, job, position, input, judge);
        return channel.read(runs.evaluate(channel.request("runtime.evaluate", query)), Run.class);
    }

    @Override
    public ToolTask executing(UUID id) {
        return channel.read(runs.executing(channel.request("runtime.executing", id)), ToolTask.class);
    }

    @Override
    public boolean submitted(Actor actor, String key, String idem) {
        var query = new RunCalls.Submitted(Subject.of(actor), key, idem);
        return channel.read(runs.submitted(channel.request("runtime.submitted", query)), Boolean.class);
    }

    @Override
    public Set<UUID> active(String project, Set<UUID> ids) {
        var query = new RunCalls.Active(project, ids);
        return Set.of(channel.read(runs.active(channel.request("runtime.active", query)), UUID[].class));
    }

    @Override
    public View read(Actor actor, UUID id) {
        var query = new RunCalls.Item(Subject.of(actor), id);
        return channel.read(runs.workflow(channel.request("runtime.workflow", query)), View.class);
    }
}
