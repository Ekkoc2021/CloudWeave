package io.cloudweave.model;

import io.cloudweave.domain.v1.*;
import io.cloudweave.transport.*;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import java.util.Set;
import io.cloudweave.reservation.*;
import org.apache.dubbo.common.stream.StreamObserver;
import org.apache.seata.core.context.RootContext;

@Configuration(proxyBeanMethods = false)
@Import(ReservationConfiguration.class)
public class ModelsEndpoint {
    @Bean
    ServiceBean<Models> modelRpc(ApplicationContext context, Channel channel, ModelServing serving,
            ModelDirectory directory, io.cloudweave.identity.Identities identities,
            io.cloudweave.assessment.UsageEvidence charges) {
        return DomainApplication.expose(context, Models.class, new DubboModelsTriple.ModelsImplBase() {
            @Override
            public Reply charges(Call request) {
                return channel.serve(request, "model.charges", Set.of("evaluation"),
                        AssessmentCalls.Charges.class,
                        query -> charges.read(query.subject().resolve(identities), query.runs()));
            }

            @Override
            public Reply resolve(Call request) {
                return channel.serve(request, "model.resolve",
                        Set.of("iam", "studio", "runtime", "knowledge", "tool", "evaluation"),
                        Messages.Model.class, q -> directory.target(q.subject().resolve(identities),
                                q.ref(), q.kind()).profile());
            }

            @Override
            public Reply embed(Call request) { return serving.embed(request); }

            @Override
            public Reply decide(Call request) { return serving.decide(request); }

            @Override
            public void generate(Call request, StreamObserver<Reply> observer) {
                serving.generate(request, observer);
            }

        });
    }

    @Bean
    ServiceBean<Reservations> reservationsRpc(ApplicationContext context, Channel channel, ModelReservations budget) {
        return DomainApplication.expose(context, Reservations.class, new DubboReservationsTriple.ReservationsImplBase() {
            @Override
            public Reply prepare(Call request) {
                return channel.serve(request, "model.prepare", Set.of("runtime"), Messages.Reservation.class, r -> {
                    // Only a verified Runtime prepare may attach an XID. Never trust servlet or Dubbo headers.
                    if (RootContext.inGlobalTransaction() || request.getXid().isBlank()
                            || request.getXid().length() > 128) throw io.cloudweave.common.Fault.forbidden();
                    RootContext.bind(request.getXid());
                    try {
                        return budget.prepare(r.project(), r.run(), r.tokens());
                    } finally {
                        RootContext.unbind();
                    }
                });
            }

            @Override
            public Reply ready(Call request) {
                return channel.serve(request, "model.ready", Set.of("runtime"), Messages.Reservation.class,
                        r -> budget.ready(r.project(), r.run(), r.xid()));
            }

            @Override
            public Reply release(Call request) {
                return channel.serve(request, "model.release", Set.of("runtime"), Messages.Reservation.class,
                        r -> budget.release(r.project(), r.run(), r.xid()));
            }
        });
    }
}
