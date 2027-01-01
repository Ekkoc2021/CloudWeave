package io.cloudweave.identity;

import io.cloudweave.domain.v1.*;
import io.cloudweave.transport.*;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import java.util.Set;

@Configuration(proxyBeanMethods = false)
public class IdentityEndpoint {
    @Bean
    ServiceBean<Identity> iamRpc(ApplicationContext context, Channel channel, LocalIdentities identities,
            DelegationBindings bindings, LocalDutyDirectory duties, LocalPreviewMembers previews,
            WorkspaceDirectory workspaces, AuditReceiver receiver) {
        return DomainApplication.expose(context, Identity.class, new DubboIdentityTriple.IdentityImplBase() {
            private static final Set<String> CALLERS = Set.of("studio", "runtime", "model", "knowledge", "tool", "evaluation");

            @Override
            public Reply authenticate(Call request) {
                return channel.serve(request, "iam.authenticate", CALLERS, String.class, token -> {
                    try {
                        return IdentityClient.Granted.from(identities.authenticate(token).getAttribute("actor"));
                    } catch (org.springframework.security.oauth2.server.resource.introspection.BadOpaqueTokenException bad) {
                        throw new io.cloudweave.common.Fault(401, "UNAUTHORIZED", "凭据无效");
                    }
                });
            }

            @Override
            public Reply resolve(Call request) {
                return channel.serve(request, "iam.resolve", CALLERS, Subject.class,
                        subject -> IdentityClient.Granted.from(subject.resolve(identities)));
            }

            @Override
            public Reply fresh(Call request) {
                return channel.serve(request, "iam.fresh", CALLERS, String.class, project -> {
                    workspaces.requireEnabled(project);
                    return true;
                });
            }

            @Override
            public Reply duty(Call request) {
                return channel.serve(request, "iam.duty", Set.of("runtime", "tool"), IdentityMessages.Duty.class,
                        query -> new IdentityMessages.Candidate(duties.lookup(query.project(), query.username())
                                .map(IdentityClient.Granted::from).orElse(null)));
            }

            @Override
            public Reply preview(Call request) {
                return channel.serve(request, "iam.preview", Set.of("studio"), IdentityMessages.Preview.class,
                        query -> {
                            var projection = previews.resolve(query.owner().resolve(identities),
                                    query.member(), query.version());
                            return new IdentityMessages.Projection(projection.subject(),
                                    IdentityClient.Granted.from(projection.actor()));
                        });
            }

            @Override
            public Reply bind(Call request) {
                return channel.serve(request, "iam.bind", Set.of("runtime"), IdentityMessages.Binding.class,
                        command -> {
                            identities.bind(command.subject().resolve(identities), command.run(), command.release());
                            return true;
                        });
            }

            @Override
            public Reply unbind(Call request) {
                return channel.serve(request, "iam.unbind", Set.of("runtime"), IdentityMessages.Binding.class,
                        command -> {
                            var subject = command.subject();
                            bindings.undo(subject.project(), subject.client(), subject.user(),
                                    command.run(), command.release());
                            return true;
                        });
            }

            @Override
            public Reply audit(Call request) {
                return channel.serve(request, "iam.audit", CALLERS, IdentityMessages.Entry.class,
                        entry -> receiver.receive(request.getCaller(), entry));
            }
        });
    }
}
