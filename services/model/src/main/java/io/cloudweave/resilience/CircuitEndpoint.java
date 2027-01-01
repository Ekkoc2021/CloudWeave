package io.cloudweave.resilience;

import io.cloudweave.domain.v1.*;
import io.cloudweave.transport.Channel;
import io.cloudweave.transport.DomainApplication;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;

import java.util.Set;

@Configuration(proxyBeanMethods = false)
class CircuitEndpoint {
    private static final Set<String> ALLOWED = Set.of("runtime","tool");

    @Bean
    ServiceBean<Circuits> circuitService(ApplicationContext context, Channel channel, CircuitPort breaker) {
        return DomainApplication.expose(context, Circuits.class, new DubboCircuitsTriple.CircuitsImplBase() {
            @Override
            public Reply acquire(Call call) {
                return channel.serve(call, "model.acquire", ALLOWED, CircuitPort.Key.class,
                        key -> new CircuitPort.Lease(breaker.acquire(key).orElse(null)));
            }

            @Override
            public Reply finish(Call call) {
                return channel.serve(call, "model.finish", ALLOWED, CircuitPort.Completion.class, cmd -> {
                    breaker.finish(cmd.permit(), cmd.failed(), cmd.threshold(), cmd.cooldownSeconds());
                    return true;
                });
            }

            @Override
            public Reply abandon(Call call) {
                return channel.serve(call, "model.abandon", ALLOWED, CircuitPort.Permit.class, permit -> {
                    breaker.abandon(permit);
                    return true;
                });
            }

            @Override
            public Reply states(Call call) {
                return channel.serve(call, "model.states", Set.of("runtime"), String.class, breaker::list);
            }
        });
    }
}
