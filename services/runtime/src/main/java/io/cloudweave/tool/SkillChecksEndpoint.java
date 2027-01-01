package io.cloudweave.tool;

import io.cloudweave.domain.v1.*;
import io.cloudweave.identity.Identities;
import io.cloudweave.transport.*;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import java.util.Set;

@Configuration(proxyBeanMethods = false)
class SkillChecksEndpoint {
    @Bean
    ServiceBean<SkillChecks> skillChecksRpc(ApplicationContext context, Channel channel,
            SkillValidation skills, Identities identities) {
        return DomainApplication.expose(context, SkillChecks.class, new DubboSkillChecksTriple.SkillChecksImplBase() {
            @Override
            public Reply check(Call request) {
                return channel.serve(request, "runtime.skillCheck", Set.of("tool"),
                        ToolMessages.Definition.class, q -> {
                            skills.verify(q.caller().readOnly(identities), q.key(), q.spec());
                            return true;
                        });
            }
        });
    }
}
