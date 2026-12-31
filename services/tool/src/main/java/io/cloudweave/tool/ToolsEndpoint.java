package io.cloudweave.tool;

import io.cloudweave.domain.v1.*;
import io.cloudweave.transport.*;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import java.util.Set;
import io.cloudweave.common.*;
import io.cloudweave.identity.Identities;
import io.cloudweave.runtime.*;
import io.cloudweave.catalog.Catalog;
import io.cloudweave.production.Guard;

@Configuration(proxyBeanMethods = false)
public class ToolsEndpoint {
    @Bean
    ServiceBean<Tools> toolRpc(ApplicationContext context, Channel channel, ToolCatalog tools,
            ToolDispatch dispatch, Identities identities, RunStore runs, Catalog catalog, Guard guard,
            ToolApprovals approvals, io.cloudweave.identity.DutyDirectory duty) {
        return DomainApplication.expose(context, Tools.class, new DubboToolsTriple.ToolsImplBase() {
            @Override
            public Reply pending(Call request) {
                return channel.serve(request, "tool.pending", Set.of("iam"), Subject.class,
                        s -> new Messages.Pending(approvals.pendingIds(s.resolve(identities))));
            }

            @Override
            public Reply eligible(Call request) {
                return channel.serve(request, "tool.eligible", Set.of("iam"), Messages.Notice.class,
                        q -> duty.lookup(q.project(), q.user())
                                .map(actor -> approvals.eligibleForNotice(actor, q.task(), q.expired())).orElse(false));
            }

            @Override
            public Reply parameters(Call request) {
                return channel.serve(request, "tool.parameters", Set.of("iam"), String.class,
                        project -> new Messages.Parameters(tools.projectParameters(Json.key(project))));
            }

            @Override
            public Reply invoke(Call request) {
                return channel.serve(request, "tool.invoke", Set.of("runtime"), Messages.Invoke.class, v -> {
                    var task = runs.executing(v.run());
                    var actor = identities.resolve(task.project(), task.client(), task.user(), task.authUntil());
                    var key = task.run().agentKey();
                    var spec = catalog.version(actor, key, task.run().releaseId()).spec();
                    var target = tools.validate(actor, spec).stream()
                            .filter(t -> t.binding().name().equals(v.name())).findFirst().orElseThrow(Fault::forbidden);
                    var field = target.binding().parameter();
                    var inputs = task.input().inputs();
                    if (inputs == null || !actor.canCall(v.name(), inputs.get(field))) throw Fault.forbidden();
                    var expected = target.schema() == null
                            ? com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode().put(field, inputs.get(field))
                            : ContractSchema.arguments(target.schema(), inputs, true);
                    if (!expected.equals(v.args())) throw Fault.forbidden();
                    var execution = new Execution(task, actor, spec, (event, data) -> {});
                    return dispatch.execute(v.run(), target, expected, () -> {
                        tools.verify(actor, key, spec);
                        if (target.contract() != null && !JointAccess.allows(actor, v.name(), target.contract(), expected))
                            throw Fault.forbidden();
                        guard.before(execution, v.name());
                    });
                });
            }
        });
    }
}
