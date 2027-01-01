package io.cloudweave.tool;

import io.cloudweave.common.Fault;
import io.cloudweave.domain.v1.*;
import io.cloudweave.identity.Identities;
import io.cloudweave.transport.*;
import io.cloudweave.workflow.TicketPort;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import java.util.Set;

@Configuration(proxyBeanMethods = false)
class PoliciesEndpoint {
    @Bean
    ServiceBean<ToolPolicies> policiesRpc(ApplicationContext context, Channel channel, ToolCatalog tools,
            ToolApprovals approvals, ToolInspectionPort preview, TicketPort tickets, Identities identities) {
        return DomainApplication.expose(context, ToolPolicies.class, new DubboToolPoliciesTriple.ToolPoliciesImplBase() {
            private static final Set<String> READERS = Set.of("studio", "runtime", "evaluation");

            @Override
            public Reply configure(Call request) {
                return channel.serve(request, "tool.configure", Set.of("studio"), ToolMessages.Configuration.class,
                        q -> approvals.configure(q.owner().resolve(identities), q.key(), q.change()));
            }

            @Override
            public Reply unattended(Call request) {
                return channel.serve(request, "tool.unattended", Set.of("evaluation"), ToolMessages.Examples.class, q -> {
                    approvals.requireUnattended(q.caller().resolve(identities), q.key(), q.spec(), q.samples());
                    return true;
                });
            }

            @Override
            public Reply approvalCheck(Call request) {
                return channel.serve(request, "tool.approvalCheck", Set.of("runtime"), ToolMessages.Admission.class,
                        q -> approvals.admission(q.caller().resolve(identities), q.key(), q.release(),
                                q.input(), q.idem(), null));
            }

            @Override
            public Reply approvalBind(Call request) {
                return channel.serve(request, "tool.approvalBind", Set.of("runtime"), ToolMessages.Binding.class, cmd -> {
                    var q = cmd.admission();
                    if (cmd.run() == null || !approvals.admission(q.caller().resolve(identities), q.key(),
                            q.release(), q.input(), q.idem(), cmd.run())) throw Fault.conflict("Approval changed");
                    return true;
                });
            }

            @Override
            public Reply approvalRollback(Call request) {
                return channel.serve(request, "tool.approvalRollback", Set.of("runtime"),
                        ToolMessages.Rollback.class, q -> {
                            approvals.rollback(q.caller().project(), q.caller().client(), q.caller().user(), q.run());
                            return true;
                        });
            }

            @Override
            public Reply inspect(Call request) {
                return channel.serve(request, "tool.inspect", Set.of("studio"), ToolMessages.Inspection.class, q -> {
                    var member = q.caller().readOnly(identities);
                    if (q.child()) {
                        preview.validateChild(member, q.key(), q.spec(), q.input(), q.guardRevision());
                        return true;
                    }
                    return preview.evaluate(member, q.key(), q.spec(), q.input(), q.guardRevision());
                });
            }

            @Override
            public Reply verify(Call request) {
                return channel.serve(request, "tool.verify", READERS, ToolMessages.Definition.class, q -> {
                    tools.verify(q.caller().readOnly(identities), q.key(), q.spec());
                    return true;
                });
            }

            @Override
            public Reply validate(Call request) {
                return channel.serve(request, "tool.validate", READERS, ToolMessages.Validation.class, q -> {
                    var actor = q.caller().readOnly(identities);
                    if (q.checkInputs()) tools.validateInputs(actor, q.spec(), q.inputs());
                    else tools.validateDefinition(actor, q.spec());
                    return true;
                });
            }

            @Override
            public Reply offers(Call request) {
                return channel.serve(request, "tool.offers", Set.of("runtime"), ToolMessages.OfferRequest.class,
                        q -> new ToolMessages.Choices(tools.offers(q.caller().resolve(identities), q.spec(),
                                q.inputs(), q.visible())));
            }

            @Override
            public Reply ticketDestination(Call request) {
                return channel.serve(request, "tool.ticketDestination", Set.of("runtime", "studio"),
                        String.class, tickets::endpoint);
            }

            @Override
            public Reply ticketRequest(Call request) {
                return channel.serve(request, "tool.ticketRequest", Set.of("runtime"), ToolMessages.Ticket.class, q ->
                        tickets.requestAt(q.destination(), q.project(), q.id(), q.ticket(), q.version(), q.method()));
            }
        });
    }
}
