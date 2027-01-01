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
import io.cloudweave.catalog.CatalogPort;
import io.cloudweave.production.GuardPort;

@Configuration(proxyBeanMethods = false)
public class ToolsEndpoint {
    @Bean
    ServiceBean<Tools> toolRpc(ApplicationContext context, Channel channel, ToolCatalog tools,
            ToolInvocation invocation, Identities identities,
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
                return channel.serve(request, "tool.parameters", Set.of("iam", "studio", "runtime", "evaluation"), String.class,
                        project -> new Messages.Parameters(tools.projectParameters(Json.key(project))));
            }

            @Override
            public Reply invoke(Call request) {
                return channel.serve(request, "tool.invoke", Set.of("runtime"), Messages.Invoke.class, v -> {
                    return invocation.invoke(v.run(), v.name(), v.args());
                });
            }
        });
    }
}
