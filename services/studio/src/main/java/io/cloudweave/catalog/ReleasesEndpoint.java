package io.cloudweave.catalog;

import io.cloudweave.domain.v1.*;
import io.cloudweave.transport.*;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import java.util.Set;

@Configuration(proxyBeanMethods = false)
public class ReleasesEndpoint {
    @Bean
    ServiceBean<Releases> studioRpc(ApplicationContext context, Channel channel, Catalog catalog, io.cloudweave.identity.Identities identities,
            PublishedDirectory publishedDirectory, io.cloudweave.assessment.CandidateDirectory candidates) {
        return DomainApplication.expose(context, Releases.class, new DubboReleasesTriple.ReleasesImplBase() {
            @Override
            public Reply published(Call request) {
                return publishedDirectory.published(request);
            }

            @Override
            public Reply candidate(Call request) {
                return channel.serve(request, "studio.candidate", Set.of("evaluation"),
                        AssessmentCalls.Candidate.class,
                        query -> candidates.state(query.subject().resolve(identities), query.key()));
            }

            @Override
            public Reply version(Call request) {
                return channel.serve(request, "studio.version", Set.of("runtime"), Messages.Version.class,
                        v -> {
                            var actor = v.subject().resolve(identities);
                            var current = v.admission()
                                    ? catalog.availableVersion(actor, v.key(), v.release())
                                    : catalog.version(actor, v.key(), v.release());
                            // Authorization precedes validation. A digest never grants access.
                            if (current.id().equals(v.release()) && v.validator() != null
                                    && v.validator().equals(ReleaseDigest.of(current.spec()))) {
                                return new Catalog.Published(current.id(), null);
                            }
                            return current;
                        });
            }
        });
    }
}
