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
    ServiceBean<Evaluations> evaluationRpc(ApplicationContext context, Channel channel, RegressionGate gate, io.cloudweave.identity.Identities identities,
            io.cloudweave.assessment.PinnedJobs jobs,
            io.cloudweave.assessment.AdmissionEvidence admission) {
        return DomainApplication.expose(context, Evaluations.class, new DubboEvaluationsTriple.EvaluationsImplBase() {
            @Override
            public Reply pinned(Call request) {
                return channel.serve(request, "evaluation.pinned", Set.of("studio"),
                        AssessmentCalls.Pinned.class,
                        query -> jobs.owns(query.subject().resolve(identities), query.key(), query.release()));
            }

            @Override
            public Reply verify(Call request) {
                return channel.serve(request, "evaluation.verify", Set.of("studio"),
                        AssessmentCalls.Verify.class, query -> {
                            gate.verifyLocked(query.subject().resolve(identities), query.key(), query.candidate());
                            return true;
                        });
            }

            @Override
            public Reply admission(Call request) {
                return channel.serve(request, "evaluation.admission", Set.of("studio"),
                        AssessmentCalls.Admission.class, query -> {
                            admission.requirePass(query.subject().resolve(identities), query.evidence());
                            return true;
                        });
            }

            @Override
            public Reply prepare(Call request) {
                return channel.serve(request, "evaluation.prepare", Set.of("studio"), Messages.Prepare.class,
                        v -> gate.prepare(v.subject().resolve(identities), v.key(), v.revision(), v.deploymentVersion()));
            }
        });
    }
}
