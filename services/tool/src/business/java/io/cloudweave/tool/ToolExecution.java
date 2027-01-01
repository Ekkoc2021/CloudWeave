package io.cloudweave.tool;

import com.fasterxml.jackson.databind.JsonNode;
import io.cloudweave.catalog.CatalogPort;
import io.cloudweave.common.*;
import io.cloudweave.identity.Identities;
import io.cloudweave.production.GuardPort;
import io.cloudweave.runtime.RunStorePort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import java.util.UUID;

/** Resolve the running task at the owner before dereferencing any tool configuration. */
@Component
record ToolExecution(ToolCatalog tools, ToolDispatch dispatch, Identities identities,
        ObjectProvider<RunStorePort> runs, CatalogPort catalog, GuardPort guard) implements ToolInvocation {
    @Override
    public String invoke(UUID run, String name, JsonNode args) {
        var task = runs.getObject().executing(run);
        var actor = identities.resolve(task.project(), task.client(), task.user(), task.authUntil());
        var key = task.agentKey();
        var spec = catalog.version(actor, key, task.releaseId()).spec();
        var target = tools.validate(actor, spec).stream()
                .filter(t -> t.binding().name().equals(name)).findFirst().orElseThrow(Fault::forbidden);
        var field = target.binding().parameter();
        var inputs = task.inputs();
        if (!actor.canUse(key) || inputs == null || !io.cloudweave.identity.Rights.validValue(inputs.get(field))
                || !actor.canCall(name, inputs.get(field))) throw Fault.forbidden();
        var expected = target.schema() == null
                ? com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode().put(field, inputs.get(field))
                : ContractSchema.arguments(target.schema(), inputs, true);
        if (!expected.equals(args)) throw Fault.forbidden();
        return dispatch.execute(run, target, expected, () -> {
            tools.verify(actor, key, spec);
            if (target.contract() != null && !JointAccess.allows(actor, name, target.contract(), expected))
                throw Fault.forbidden();
            identities.fresh(actor);
            if (guard.tools(actor.project()).disabled().contains(name)) throw Fault.forbidden();
        });
    }
}
