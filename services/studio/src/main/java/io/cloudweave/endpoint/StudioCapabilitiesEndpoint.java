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
public class StudioCapabilitiesEndpoint {
    @Bean
    ServiceBean<StudioCapabilities> studioCapabilities(ApplicationContext context, Channel channel, Identities identities,
            CatalogPort catalogPort,
            LaunchRulesPort launchRulesPort,
            RolloutsPort rolloutsPort,
            ProjectRulesPort projectRulesPort,
            FlowCatalogPort flowCatalogPort) {
        return DomainApplication.expose(context, StudioCapabilities.class,
                new DubboStudioCapabilitiesTriple.StudioCapabilitiesImplBase() {

            @Override
            public Reply draft(Call request) {
                return channel.serve(request, "studio.draft", Set.of("evaluation", "tool"),
                        StudioCapabilitiesWire.DraftRequest.class, q -> catalogPort.draft(q.actor().resolve(identities), q.key()));
            }

            @Override
            public Reply stage(Call request) {
                return channel.serve(request, "studio.stage", Set.of("evaluation"),
                        StudioCapabilitiesWire.StageRequest.class, q -> catalogPort.stage(q.actor().resolve(identities), q.key(), q.expected()));
            }

            @Override
            public Reply availableVersion(Call request) {
                return channel.serve(request, "studio.availableVersion", Set.of("runtime", "evaluation", "tool"),
                        StudioCapabilitiesWire.AvailableVersionRequest.class, q -> catalogPort.availableVersion(q.actor().resolve(identities), q.key(), q.id()));
            }

            @Override
            public Reply releaseVersion(Call request) {
                return channel.serve(request, "studio.releaseVersion", Set.of("runtime", "evaluation", "tool"),
                        StudioCapabilitiesWire.ReleaseVersionRequest.class, q -> catalogPort.version(q.actor().readOnly(identities), q.key(), q.id()));
            }

            @Override
            public Reply validateDelegate(Call request) {
                return channel.serve(request, "studio.validateDelegate", Set.of("runtime"),
                        StudioCapabilitiesWire.ValidateDelegateRequest.class, q -> {
                                catalogPort.validateDelegate(q.actor().resolve(identities), q.parent(), q.spec());
                                return true;
                            });
            }

            @Override
            public Reply launch(Call request) {
                return channel.serve(request, "studio.launch", Set.of("runtime", "tool", "knowledge"),
                        StudioCapabilitiesWire.LaunchRequest.class, q -> launchRulesPort.current(q.project()));
            }

            @Override
            public Reply choose(Call request) {
                return channel.serve(request, "studio.choose", Set.of("runtime", "tool"),
                        StudioCapabilitiesWire.ChooseRequest.class, q -> rolloutsPort.choose(q.actor().resolve(identities), q.key(), q.active()));
            }

            @Override
            public Reply rules(Call request) {
                return channel.serve(request, "studio.rules", Set.of("runtime", "tool", "evaluation", "model", "knowledge"),
                        StudioCapabilitiesWire.RulesRequest.class, q -> projectRulesPort.current(q.project()));
            }

            @Override
            public Reply quota(Call request) {
                return channel.serve(request, "studio.quota", Set.of("runtime"),
                        StudioCapabilitiesWire.QuotaRequest.class, q -> projectRulesPort.update(q.actor().resolve(identities), q.change()));
            }

            @Override
            public Reply flow(Call request) {
                return channel.serve(request, "studio.flow", Set.of("runtime"),
                        StudioCapabilitiesWire.FlowRequest.class, q -> flowCatalogPort.resolve(q.actor().resolve(identities), q.ref()));
            }

            @Override
            public Reply reviewObjects(Call request) {
                return channel.serve(request, "studio.reviewObjects", Set.of("runtime"),
                        StudioCapabilitiesWire.ReviewObjectsRequest.class, q -> {
                                flowCatalogPort.checkReviewObjects(q.actor().resolve(identities), q.plan(), q.input(), q.visited());
                                return true;
                            });
            }
        });
    }
}
