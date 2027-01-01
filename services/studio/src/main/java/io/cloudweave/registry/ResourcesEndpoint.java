package io.cloudweave.registry;

import io.cloudweave.common.Fault;
import io.cloudweave.domain.v1.*;
import io.cloudweave.identity.Identities;
import io.cloudweave.production.GuardPolicy;
import io.cloudweave.transport.*;
import io.cloudweave.transport.RemoteRegistry.*;
import io.cloudweave.registry.RegistryPort.Kind;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import java.util.Set;

/** Resource schemas are selected by the owner. No remote class names or SQL fragments. */
@Configuration(proxyBeanMethods = false)
public class ResourcesEndpoint {
    private static final Set<String> READERS = Set.of("runtime", "model", "knowledge", "evaluation");

    private static Class<?> allowed(String domain, Kind kind, boolean write) {
        boolean valid = switch (domain) {
            case "model" -> kind == Kind.MODEL || kind == Kind.POLICY || kind == Kind.MODEL_POOL;
            case "knowledge" -> kind == Kind.RETRIEVAL;
            case "runtime" -> kind == Kind.MEMORY || kind == Kind.GUARD
                    || !write && (kind == Kind.POLICY || kind == Kind.SKILL || kind == Kind.QUOTA);
            case "evaluation" -> !write && (kind == Kind.MODEL || kind == Kind.RETRIEVAL);
            default -> false;
        };
        if (!valid) throw Fault.forbidden();
        return switch (kind) {
            case MEMORY -> io.cloudweave.context.MemoryProfile.class;
            case GUARD -> GuardPolicy.class;
            case QUOTA -> io.cloudweave.governance.Quota.class;
            case POLICY -> io.cloudweave.resilience.ResiliencePolicy.class;
            case SKILL -> io.cloudweave.skill.SkillProfile.class;
            case MODEL_POOL -> io.cloudweave.model.PoolRevision.class;
            case MODEL -> io.cloudweave.model.ModelProfile.class;
            case RETRIEVAL -> io.cloudweave.knowledge.RetrievalProfile.class;
            default -> throw Fault.forbidden();
        };
    }

    @Bean
    ServiceBean<Resources> resources(ApplicationContext context, Channel channel, Registry registry,
            Identities identities, com.fasterxml.jackson.databind.ObjectMapper mapper) {
        return DomainApplication.expose(context, Resources.class, new DubboResourcesTriple.ResourcesImplBase() {
            @Override
            public Reply epoch(Call request) {
                return channel.serve(request, "studio.epoch", Set.of("runtime"),
                        RemoteRegistry.Scope.class, q -> registry.epoch(q.project()));
            }

            @Override
            public Reply guardHead(Call request) {
                return channel.serve(request, "studio.guardHead", Set.of("runtime"),
                        RemoteRegistry.Scope.class, q -> registry.head(q.project(), Kind.GUARD, GuardPolicy.class));
            }

            @Override
            public Reply save(Call request) {
                return channel.serve(request, "studio.save", Set.of("runtime", "model", "knowledge"),
                        Mutation.class, q -> persist(q, allowed(request.getCaller(), q.kind(), true)));
            }

            private <T> Registry.Item<T> persist(Mutation q, Class<T> type) {
                var actor = q.caller().resolve(identities);
                if (q.kind() == Kind.GUARD || q.kind() == Kind.MODEL_POOL) actor.own();
                if (q.kind() == Kind.MODEL_POOL && (!"project".equals(q.key()) || !q.change().enabled()))
                    throw Fault.forbidden();
                var change = new Registry.Change<>(q.change().expectedRevision(), q.change().enabled(),
                        mapper.convertValue(q.change().config(), type));
                return registry.save(actor, q.kind(), q.key(), change, type);
            }

            @Override
            public Reply listItems(Call request) {
                return channel.serve(request, "studio.items", READERS, Lookup.class,
                        q -> registry.list(q.caller().resolve(identities), q.kind(),
                                allowed(request.getCaller(), q.kind(), false)));
            }

            @Override
            public Reply find(Call request) {
                return channel.serve(request, "studio.find", READERS, Lookup.class,
                        q -> registry.resolve(q.caller().readOnly(identities), q.kind(), q.ref(),
                                allowed(request.getCaller(), q.kind(), false)));
            }

            @Override
            public Reply batch(Call request) {
                return channel.serve(request, "studio.batch", READERS, Lookup.class,
                        q -> registry.resolveAll(q.caller().readOnly(identities), q.kind(), q.refs(),
                                allowed(request.getCaller(), q.kind(), false)));
            }
        });
    }
}
