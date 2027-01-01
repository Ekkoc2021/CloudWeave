package io.cloudweave.governance;

import io.cloudweave.domain.v1.*;
import io.cloudweave.identity.Identities;
import io.cloudweave.resilience.AttemptLog;
import io.cloudweave.transport.*;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;

import java.util.Set;

@Configuration(proxyBeanMethods = false)
class AdmissionEndpoint {
    @Bean
    ServiceBean<AdmissionControl> admissionService(ApplicationContext context, Channel channel, Identities identities,
            SearchAdmission admission, AttemptLog attempts, WindowAudit audit, QuotaWindows windows) {
        return DomainApplication.expose(context, AdmissionControl.class,
                new DubboAdmissionControlTriple.AdmissionControlImplBase() {
            @Override
            public Reply acquire(Call call) {
                return channel.serve(call, "runtime.searchAcquire", Set.of("knowledge"), Subject.class,
                        actor -> admission.acquire(actor.resolve(identities)));
            }

            @Override
            public Reply release(Call call) {
                return channel.serve(call, "runtime.searchRelease", Set.of("knowledge"), GovernanceWire.Access.class,
                        end -> {
                            admission.release(end.actor().resolve(identities), end.id());
                            return true;
                        });
            }

            @Override
            public Reply attempts(Call call) {
                return channel.serve(call, "runtime.attempts", Set.of("model"), GovernanceWire.Access.class,
                        query -> attempts.recent(query.actor().resolve(identities), query.id()));
            }

            @Override
            public Reply check(Call call) {
                return channel.serve(call, "runtime.windowCheck", Set.of("studio"), GovernanceWire.Policy.class,
                        policy -> {
                            if (windows.effective(policy.quota()) == WindowMode.SECOND)
                                audit.requireConsistent(policy.project());
                            return true;
                        });
            }
        });
    }
}
