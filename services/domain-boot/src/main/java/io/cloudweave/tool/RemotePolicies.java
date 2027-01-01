package io.cloudweave.tool;

import io.cloudweave.catalog.*;
import io.cloudweave.domain.v1.ToolPolicies;
import io.cloudweave.domain.v1.Tools;
import io.cloudweave.identity.Actor;
import io.cloudweave.production.GuardPolicy;
import io.cloudweave.runtime.Run;
import io.cloudweave.transport.*;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.*;

@Component
@ConditionalOnExpression("'${cw.domain}' == 'runtime' or '${cw.domain}' == 'evaluation' or '${cw.domain}' == 'studio'")
final class RemotePolicies implements ToolInputContract, ToolApprovalsPort, ToolInspectionPort {
    @DubboReference(protocol = "tri", scope = "remote", cluster = "failfast",
            check = false, retries = 0, timeout = 20000, url = "${cw.rpc.tool:}")
    private ToolPolicies policies;
    @DubboReference(protocol = "tri", scope = "remote", cluster = "failfast",
            check = false, retries = 0, timeout = 6000, url = "${cw.rpc.tool:}")
    private Tools tools;
    private final Channel channel;

    RemotePolicies(Channel channel) {
        this.channel = channel;
    }

    @Override
    public List<String> allowed(Actor actor) {
        var names = new ArrayList<String>();
        names.add("current_date");
        names.add(Delegate.TOOL);
        names.addAll(GuardPolicy.BOX_NAMES.stream().sorted().toList());
        names.addAll(parameters(actor).keySet().stream().sorted().toList());
        return names;
    }

    @Override
    public Map<String, String> parameters(Actor actor) {
        return channel.read(tools.parameters(channel.request("tool.parameters", actor.project())),
                Messages.Parameters.class).values();
    }

    @Override
    public List<Offer> offers(Actor actor, AgentSpec spec, Map<String, String> inputs, List<String> visible) {
        var q = new ToolMessages.OfferRequest(Subject.of(actor), spec, inputs, visible);
        return channel.read(policies.offers(channel.request("tool.offers", q)), ToolMessages.Choices.class).values();
    }

    @Override
    public void verify(Actor actor, String key, AgentSpec spec) {
        var q = new ToolMessages.Definition(Subject.of(actor), key, spec);
        channel.read(policies.verify(channel.request("tool.verify", q)), Boolean.class);
    }

    @Override
    public void validateInputs(Actor actor, AgentSpec spec, Map<String, String> inputs) {
        var q = new ToolMessages.Validation(Subject.of(actor), spec, inputs, true);
        channel.read(policies.validate(channel.request("tool.validate", q)), Boolean.class);
    }

    @Override
    public void validateDefinition(Actor actor, AgentSpec spec) {
        var q = new ToolMessages.Validation(Subject.of(actor), spec, null, false);
        channel.read(policies.validate(channel.request("tool.validate", q)), Boolean.class);
    }

    @Override
    public ApprovalPolicy.Settings configure(Actor actor, String key, ApprovalPolicy.Change change) {
        var q = new ToolMessages.Configuration(Subject.of(actor), key, change);
        return channel.read(policies.configure(channel.request("tool.configure", q)), ApprovalPolicy.Settings.class);
    }

    @Override
    public void requireUnattended(Actor actor, String key, AgentSpec spec, List<Map<String, String>> samples) {
        var q = new ToolMessages.Examples(Subject.of(actor), key, spec, samples);
        channel.read(policies.unattended(channel.request("tool.unattended", q)), Boolean.class);
    }

    @Override
    public Review evaluate(Actor actor, String key, AgentSpec spec, Run.Input input, long guardRevision) {
        var q = new ToolMessages.Inspection(Subject.of(actor), key, spec, input, guardRevision, false);
        return channel.read(policies.inspect(channel.request("tool.inspect", q)), Review.class);
    }

    @Override
    public void validateChild(Actor actor, String key, AgentSpec child, Run.Input projected, long guardRevision) {
        var q = new ToolMessages.Inspection(Subject.of(actor), key, child, projected, guardRevision, true);
        channel.read(policies.inspect(channel.request("tool.inspect", q)), Boolean.class);
    }

    @Override
    public Binding authorize(Actor actor, String key, CatalogPort.Published release, Run.Input input, String idem) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive())
            throw new IllegalStateException("Missing admission transaction");
        var query = new ToolMessages.Admission(Subject.of(actor), key, release, input, idem);
        if (!channel.read(policies.approvalCheck(channel.request("tool.approvalCheck", query)), Boolean.class))
            return Binding.AUTOMATIC;
        return run -> {
            var rollback = new ToolMessages.Rollback(query.caller(), run);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCompletion(int status) {
                    if (status != STATUS_ROLLED_BACK) return;
                    try {
                        channel.read(policies.approvalRollback(channel.request("tool.approvalRollback", rollback)),
                                Boolean.class);
                    } catch (RuntimeException failed) {
                        org.slf4j.LoggerFactory.getLogger(RemotePolicies.class)
                                .error("Approval rollback unresolved run={} reason={}", run, failed.getClass().getSimpleName());
                    }
                }
            });
            var cmd = new ToolMessages.Binding(query, run);
            channel.read(policies.approvalBind(channel.request("tool.approvalBind", cmd)), Boolean.class);
        };
    }
}
