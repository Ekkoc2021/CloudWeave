package io.cloudweave.runtime;

import io.cloudweave.domain.v1.*;
import io.cloudweave.transport.*;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import java.util.Set;

@Configuration(proxyBeanMethods = false)
public class RunsEndpoint {
    @Bean
    ServiceBean<Runs> runtimeRpc(ApplicationContext context, Channel channel, RunStore store,
            AssessmentEvidence evidence, io.cloudweave.identity.Identities identities,
            io.cloudweave.workflow.Workflows flows, io.cloudweave.identity.DutyDirectory duty) {
        return DomainApplication.expose(context, Runs.class, new DubboRunsTriple.RunsImplBase() {
            @Override
            public Reply pending(Call request) {
                return channel.serve(request, "runtime.pending", Set.of("iam"), Subject.class,
                        s -> new Messages.Pending(flows.reviews(s.resolve(identities)).stream().map(r -> r.execution().id()).toList()));
            }

            @Override
            public Reply eligible(Call request) {
                return channel.serve(request, "runtime.eligible", Set.of("iam"), Messages.Notice.class,
                        q -> duty.lookup(q.project(), q.user())
                                .map(actor -> flows.eligibleForNotice(actor, q.task())).orElse(false));
            }

            @Override
            public Reply evaluate(Call request) {
                return channel.serve(request, "runtime.evaluate", Set.of("evaluation"), Messages.Evaluate.class,
                        v -> store.evaluate(v.subject().resolve(identities), v.key(), v.release(), v.job(),
                                v.position(), v.input(), v.judge()));
            }

            @Override
            public Reply capture(Call request) {
                return channel.serve(request, CaptureRequest.ACTION, Set.of("evaluation"), CaptureRequest.class,
                        query -> query.resolve(identities, evidence));
            }
        });
    }
}
