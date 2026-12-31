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
    ServiceBean<Releases> studioRpc(ApplicationContext context, Channel channel, Catalog catalog, io.cloudweave.identity.Identities identities) {
        return DomainApplication.expose(context, Releases.class, new DubboReleasesTriple.ReleasesImplBase() {
            @Override
            public Reply version(Call request) {
                return channel.serve(request, "studio.version", Set.of("runtime"), Messages.Version.class,
                        v -> catalog.version(v.subject().resolve(identities), v.key(), v.release()));
            }
        });
    }
}
