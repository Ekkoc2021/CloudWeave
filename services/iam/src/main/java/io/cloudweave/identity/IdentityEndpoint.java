package io.cloudweave.identity;

import io.cloudweave.domain.v1.*;
import io.cloudweave.transport.*;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import java.util.Set;

@Configuration(proxyBeanMethods = false)
public class IdentityEndpoint {
    @Bean
    ServiceBean<Identity> iamRpc(ApplicationContext context, Channel channel, Identities identities) {
        return DomainApplication.expose(context, Identity.class, new DubboIdentityTriple.IdentityImplBase() {
            private static final Set<String> CALLERS = Set.of("studio", "runtime", "model", "knowledge", "tool", "evaluation");

            @Override
            public Reply authenticate(Call request) {
                return channel.serve(request, "iam.authenticate", CALLERS, String.class, token -> {
                    try {
                        return IdentityClient.Granted.from(identities.authenticate(token).getAttribute("actor"));
                    } catch (org.springframework.security.oauth2.server.resource.introspection.BadOpaqueTokenException bad) {
                        throw new io.cloudweave.common.Fault(401, "UNAUTHORIZED", "凭据无效");
                    }
                });
            }

            @Override
            public Reply resolve(Call request) {
                return channel.serve(request, "iam.resolve", Set.of("runtime"), Subject.class,
                        subject -> IdentityClient.Granted.from(subject.resolve(identities)));
            }
        });
    }
}
