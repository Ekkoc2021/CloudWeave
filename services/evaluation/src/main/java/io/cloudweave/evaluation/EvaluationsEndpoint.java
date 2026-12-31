package io.cloudweave.evaluation;

import io.cloudweave.domain.v1.*;
import io.cloudweave.transport.*;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import java.util.Set;

@Configuration(proxyBeanMethods = false)
public class EvaluationsEndpoint {
    @Bean
    ServiceBean<Evaluations> evaluationRpc(ApplicationContext context, Channel channel, RegressionGate gate, io.cloudweave.identity.Identities identities) {
        return DomainApplication.expose(context, Evaluations.class, new DubboEvaluationsTriple.EvaluationsImplBase() {
            @Override
            public Reply prepare(Call request) {
                return channel.serve(request, "evaluation.prepare", Set.of("studio"), Messages.Prepare.class,
                        v -> gate.prepare(v.subject().resolve(identities), v.key(), v.revision(), v.deploymentVersion()));
            }
        });
    }
}
