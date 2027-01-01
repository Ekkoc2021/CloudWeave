package io.cloudweave.endpoint;

import io.cloudweave.catalog.*;
import io.cloudweave.context.*;
import io.cloudweave.governance.*;
import io.cloudweave.knowledge.*;
import io.cloudweave.production.*;
import io.cloudweave.registry.RegistryPort;
import io.cloudweave.skill.Compaction;
import io.cloudweave.workflow.*;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.Identities;
import io.cloudweave.transport.*;
import java.util.*;
import io.cloudweave.domain.v1.*;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;

@Configuration(proxyBeanMethods = false)
public class RuntimeCapabilitiesEndpoint {
    @Bean
    ServiceBean<RuntimeCapabilities> runtimeCapabilities(ApplicationContext context, Channel channel, Identities identities,
            TrialMetrics trialMetrics,
            MemoryPlansPort memoryPlansPort,
            List<ReleaseCheck> checks,
            FlowChecks flowChecks,
            CitationHistory citationHistory,
            GuardPort guardPort,
            Compaction compaction) {
        return DomainApplication.expose(context, RuntimeCapabilities.class,
                new DubboRuntimeCapabilitiesTriple.RuntimeCapabilitiesImplBase() {

            @Override
            public Reply trialStats(Call request) {
                return channel.serve(request, "runtime.trialStats", Set.of("studio"),
                        RuntimeCapabilitiesWire.TrialStatsRequest.class, q -> trialMetrics.stats(q.trial(), q.release()));
            }

            @Override
            public Reply memory(Call request) {
                return channel.serve(request, "runtime.memory", Set.of("studio"),
                        RuntimeCapabilitiesWire.MemoryRequest.class, q -> memoryPlansPort.resolve(q.actor().readOnly(identities), q.spec()));
            }

            @Override
            public Reply validateRelease(Call request) {
                return channel.serve(request, "runtime.validateRelease", Set.of("studio"),
                        RuntimeCapabilitiesWire.ValidateReleaseRequest.class, q -> {
                                checks.forEach(check -> check.validate(q.actor().resolve(identities), q.spec()));
                                return true;
                            });
            }

            @Override
            public Reply validateFlow(Call request) {
                return channel.serve(request, "runtime.validateFlow", Set.of("studio"),
                        RuntimeCapabilitiesWire.ValidateFlowRequest.class, q -> {
                                flowChecks.validate(q.definition());
                                return true;
                            });
            }

            @Override
            public Reply scheduled(Call request) {
                return channel.serve(request, "runtime.scheduled", Set.of("studio"),
                        RuntimeCapabilitiesWire.ScheduledRequest.class, q -> flowChecks.scheduled(q.project(), q.target(), q.version()));
            }

            @Override
            public Reply cited(Call request) {
                return channel.serve(request, "runtime.cited", Set.of("knowledge"),
                        RuntimeCapabilitiesWire.CitedRequest.class, q -> citationHistory.cited(q.actor().resolve(identities), q.id()));
            }

            @Override
            public Reply guard(Call request) {
                return channel.serve(request, "runtime.guard", Set.of("studio", "tool"),
                        RuntimeCapabilitiesWire.GuardRequest.class, q -> guardPort.tools(q.project()));
            }

            @Override
            public Reply previewText(Call request) {
                return channel.serve(request, "runtime.previewText", Set.of("studio"),
                        RuntimeCapabilitiesWire.PreviewTextRequest.class, q -> {
                            guardPort.preview(q.owner().resolve(identities), q.revision(), q.text(), q.fields());
                            return true;
                        });
            }

            @Override
            public Reply checkText(Call request) {
                return channel.serve(request, "runtime.checkText", Set.of("studio", "tool", "knowledge"),
                        RuntimeCapabilitiesWire.CheckTextRequest.class, q -> {
                                guardPort.check(q.actor().resolve(identities), q.text(), q.fields());
                                return true;
                            });
            }

            @Override
            public Reply compact(Call request) {
                return channel.serve(request, "runtime.compact", Set.of("studio"),
                        RuntimeCapabilitiesWire.CompactRequest.class, q -> compaction.preview(q.text()));
            }
        });
    }
}
