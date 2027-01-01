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
public class KnowledgeCapabilitiesEndpoint {
    @Bean
    ServiceBean<KnowledgeCapabilities> knowledgeCapabilities(ApplicationContext context, Channel channel, Identities identities,
            RetrievalPlansPort retrievalPlansPort,
            SearchCheck searchCheck) {
        return DomainApplication.expose(context, KnowledgeCapabilities.class,
                new DubboKnowledgeCapabilitiesTriple.KnowledgeCapabilitiesImplBase() {

            @Override
            public Reply retrieval(Call request) {
                return channel.serve(request, "knowledge.retrieval", Set.of("runtime", "studio"),
                        KnowledgeCapabilitiesWire.RetrievalRequest.class, q -> retrievalPlansPort.resolve(q.actor().readOnly(identities), q.ref(), q.base(), q.topK()));
            }

            @Override
            public Reply verifyRetrieval(Call request) {
                return channel.serve(request, "knowledge.verifyRetrieval", Set.of("runtime", "studio"),
                        KnowledgeCapabilitiesWire.VerifyRetrievalRequest.class, q -> {
                                retrievalPlansPort.verify(q.actor().readOnly(identities), q.spec());
                                return true;
                            });
            }

            @Override
            public Reply validateSearch(Call request) {
                return channel.serve(request, "knowledge.validateSearch", Set.of("runtime"),
                        KnowledgeCapabilitiesWire.ValidateSearchRequest.class, q -> {
                                searchCheck.check(q.actor().resolve(identities), q.spec());
                                return true;
                            });
            }
        });
    }
}
