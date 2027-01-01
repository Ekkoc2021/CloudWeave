package io.cloudweave.model;

import static io.cloudweave.model.ModelProfile.Kind.*;

import io.cloudweave.common.*;
import io.cloudweave.identity.Actor;
import io.cloudweave.registry.RegistryPort;

import org.springframework.stereotype.Service;
import org.springframework.util.ConcurrentLruCache;

import java.net.URI;
import java.util.*;

@Service
public class ModelDirectory implements ModelDirectoryPort {
    public record Provider(
            String alias, ModelProfile.Kind kind, Set<String> allowedModels, boolean configured) {}




    private record CacheKey(String project, ModelProfile profile) {}

    private final RegistryPort registry;
    private final Map<String, ProviderSettings.Backend> providers = new TreeMap<>();
    private final ModelProperties defaults;
    private PoolRouter router;

    @org.springframework.beans.factory.annotation.Autowired
    void attach(PoolRouter router) {
        this.router = router;
    }

    private boolean pooled(String project, String alias) {
        return router != null && router.manages(project, alias);
    }

    private final ModelClientFactory factory;
    private final ConcurrentLruCache<CacheKey, ModelPort> clients;

    ModelDirectory(
            RegistryPort registry,
            ModelProperties defaults,
            ProviderSettings settings,
            ModelClientFactory factory) {
        this.factory = factory;
        this.registry = registry;
        this.defaults = defaults;
        register(
                new ProviderSettings.Backend(
                        "*",
                        "chat",
                        CHAT,
                        defaults.chatUrl(),
                        defaults.chatKey(),
                        Set.of(defaults.chatName())),
                false);
        register(
                new ProviderSettings.Backend(
                        "*",
                        "embed",
                        EMBEDDING,
                        defaults.embedUrl(),
                        defaults.embedKey(),
                        Set.of(defaults.embedName())),
                false);
        for (var item : settings.backends()) {
            Json.key(item.project());
            Json.key(item.alias());
            if (item.allowedModels() == null
                    || item.allowedModels().isEmpty()
                    || Set.of("chat", "embed").contains(item.alias()))
                throw new IllegalStateException(
                        "Provide an explicit model allowlist and unique provider alias");
            register(item, settings.allowLoopback());
        }
        clients = new ConcurrentLruCache<>(64, this::create);
    }

    private void register(ProviderSettings.Backend b, boolean loopback) {
        URI u = URI.create(b.url());
        boolean local = loopback && "127.0.0.1".equals(u.getHost()) && "http".equals(u.getScheme());
        if (b.kind() == null
                || u.getHost() == null
                || (!local && !"https".equals(u.getScheme()))
                || u.getUserInfo() != null
                || u.getQuery() != null
                || u.getFragment() != null
                || providers.putIfAbsent(b.project() + "/" + b.alias(), b) != null)
            throw new IllegalStateException("Invalid or duplicate inference backend");
    }

    public List<Provider> visible(Actor a) {
        a.manage();
        return providers.values().stream()
                .filter(b -> b.project().equals("*") || b.project().equals(a.project()))
                .map(
                        b ->
                                new Provider(
                                        b.alias(),
                                        b.kind(),
                                        b.allowedModels(),
                                        pooled(a.project(), b.alias()) || (b.key() != null && !b.key().isBlank())))
                .toList();
    }

    private ProviderSettings.Backend backend(String project, ModelProfile profile) {
        var b =
                providers.getOrDefault(
                        project + "/" + profile.provider(),
                        providers.get("*/" + profile.provider()));
        if (b == null || b.kind() != profile.kind() || !b.allowedModels().contains(profile.model()))
            throw Fault.invalid("不允许的供应商、模型或能力类型");
        if (!pooled(project, b.alias()) && (b.key() == null || b.key().isBlank()))
            throw Fault.invalid("服务 " + profile.provider() + " 尚未配置凭证");
        return b;
    }

    public void validate(Actor actor, ModelProfile profile) {
        actor.manage();
        profile.check();
        backend(actor.project(), profile);
    }

    private ModelPort create(CacheKey key) {
        var p = key.profile();
        var b = backend(key.project(), p);
        return factory.create(p, b);
    }

    public Target target(Actor actor, String ref, ModelProfile.Kind kind) {
        ModelProfile profile;
        if (ref != null)
            profile = registry.resolve(actor, RegistryPort.Kind.MODEL, ref, ModelProfile.class);
        else if (kind == CHAT)
            profile =
                    new ModelProfile(
                            "默认对话", CHAT, "chat", defaults.chatName(), null, 2048, true, true);
        else
            profile =
                    new ModelProfile(
                            "默认向量",
                            EMBEDDING,
                            "embed",
                            defaults.embedName(),
                            null,
                            null,
                            false,
                            false);
        if (profile.kind() != kind) throw Fault.invalid("模型用途与调用不匹配");
        if (pooled(actor.project(), profile.provider())) {
            var request = new PoolRouter.Request(actor, profile, backend(actor.project(), profile));
            return new Target(profile, new PooledModel(router, request, false, (in, out) -> {}, null));
        }
        return new Target(profile, clients.get(new CacheKey(actor.project(), profile)));
    }
}
