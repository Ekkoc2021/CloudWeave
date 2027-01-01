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
            io.cloudweave.workflow.Workflows flows, io.cloudweave.identity.DutyDirectory duty,
            io.cloudweave.assessment.ActiveProbes probes, ToolRunsPort toolRuns, LearningRuns learning) {
        return DomainApplication.expose(context, Runs.class, new DubboRunsTriple.RunsImplBase() {
            @Override
            public Reply learning(Call request) {
                return channel.serve(request, "runtime.learning", Set.of("studio"),
                        RunCalls.Learning.class, query -> learning.recent(
                                query.subject().resolve(identities), query.key(), query.release(), query.after()));
            }

            @Override
            public Reply examResults(Call request) {
                return channel.serve(request, "runtime.examResults", Set.of("studio"),
                        RunCalls.Exams.class, query -> learning.results(query.subject().resolve(identities),
                                query.key(), query.release(), query.exams(), query.details()));
            }

            @Override
            public Reply overlaps(Call request) {
                return channel.serve(request, "runtime.overlaps", Set.of("studio"),
                        RunCalls.Overlaps.class, query -> learning.overlaps(
                                query.subject().resolve(identities), query.key(), query.release(), query.canonical()));
            }

            @Override
            public Reply learned(Call request) {
                return channel.serve(request, "runtime.learned", Set.of("studio"),
                        RunCalls.Item.class, query -> learning.learned(query.subject().resolve(identities), query.id()));
            }

            @Override
            public Reply require(Call request) {
                return channel.serve(request, "runtime.require", Set.of("evaluation", "studio"),
                        RunCalls.Item.class, query -> store.require(query.subject().resolve(identities), query.id()));
            }

            @Override
            public Reply cancel(Call request) {
                return channel.serve(request, "runtime.cancel", Set.of("evaluation"),
                        RunCalls.Item.class, query -> store.cancel(query.subject().resolve(identities), query.id()));
            }

            @Override
            public Reply assess(Call request) {
                return channel.serve(request, "runtime.assess", Set.of("studio"), RunCalls.Assessment.class,
                        query -> store.assess(query.subject().resolve(identities), query.key(),
                                query.release(), query.test(), query.questions()));
            }

            @Override
            public Reply executing(Call request) {
                return channel.serve(request, "runtime.executing", Set.of("tool"),
                        java.util.UUID.class, store::executing);
            }

            @Override
            public Reply submitted(Call request) {
                return channel.serve(request, "runtime.submitted", Set.of("tool"),
                        RunCalls.Submitted.class, query -> toolRuns.submitted(
                                query.subject().resolve(identities), query.key(), query.idem()));
            }

            @Override
            public Reply active(Call request) {
                return channel.serve(request, "runtime.active", Set.of("tool"),
                        RunCalls.Active.class, query -> toolRuns.active(query.project(), query.ids()));
            }

            @Override
            public Reply workflow(Call request) {
                return channel.serve(request, "runtime.workflow", Set.of("evaluation"),
                        RunCalls.Item.class, query -> flows.read(query.subject().resolve(identities), query.id()));
            }

            @Override
            public Reply probeCount(Call request) {
                return channel.serve(request, "runtime.probeCount", Set.of("evaluation"),
                        AssessmentCalls.ProbeCount.class,
                        query -> probes.inFlight(query.subject().resolve(identities), query.retry()));
            }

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
