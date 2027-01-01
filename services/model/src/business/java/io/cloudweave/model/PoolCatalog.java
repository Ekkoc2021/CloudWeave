package io.cloudweave.model;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import io.cloudweave.registry.RegistryPort;
import io.cloudweave.registry.RegistryPort.Kind;
import io.cloudweave.model.PoolRevision.Entry;
import io.cloudweave.model.PoolRevision.Strategy;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@EnableConfigurationProperties(PoolProperties.class)
public class PoolCatalog {
    private final RegistryPort registry;
    private final PoolProperties deployment;
    private final CredentialVault vault;

    PoolCatalog(RegistryPort registry, PoolProperties deployment) {
        this.registry = registry;
        this.deployment = deployment;
        this.vault = deployment.groups().isEmpty() ? null : new CredentialVault(deployment.vaultKey());
    }

    public record Update(long revision, Strategy strategy, List<Edit> entries) {}
    public record Edit(String id, String group, int weight, boolean enabled, String secret) {
        @Override public String toString() { return "Edit[redacted]"; }
    }
    public record Slot(String id, String group, int weight, boolean enabled) {}
    public record View(long revision, Strategy strategy, List<Slot> entries, List<PoolProperties.Group> groups) {}

    boolean manages(String project, String provider) {
        return deployment.manages(project, provider);
    }

    // Only the head is returned by Studio, including for an explicitly emptied pool.
    RegistryPort.Item<PoolRevision> current(Actor actor) {
        var rows = registry.list(actor, Kind.MODEL_POOL, PoolRevision.class);
        if (rows.isEmpty()) return null;
        var item = rows.getFirst();
        if (rows.size() != 1 || !item.enabled() || !item.key().equals("project") || item.head() != item.revision())
            throw new Fault(503, "POOL_REVISION", "模型凭证版本不可用");
        return item;
    }

    View read(Actor actor) {
        actor.own();
        return view(actor, deployment.allowed(actor.project()).isEmpty() ? null : current(actor));
    }

    private View view(Actor actor, RegistryPort.Item<PoolRevision> row) {
        var slots = row == null ? List.<Slot>of() : row.config().entries().stream()
                .map(e -> new Slot(e.id(), e.group(), e.weight(), e.enabled())).toList();
        // Never return the names of other tenants sharing this quota.
        var groups = deployment.allowed(actor.project()).stream()
                .map(g -> new PoolProperties.Group(g.id(), g.provider(), Set.of(actor.project()), g.concurrent(),
                        g.rpm(), g.tpm(), g.leaseSeconds(), g.projectCap(), g.onlineReserve())).toList();
        return new View(row == null ? 0 : row.revision(), row == null ? Strategy.LEAST_BUSY : row.config().strategy(),
                slots, groups);
    }

    View save(Actor actor, Update change) {
        actor.own();
        var project = actor.project();
        var groups = deployment.allowed(project).stream()
                .collect(Collectors.toMap(PoolProperties.Group::id, Function.identity()));
        if (groups.isEmpty()) throw Fault.forbidden();
        if (change == null || change.strategy() == null || change.entries() == null ||
                change.entries().size() > 64 || change.revision() < 0)
            throw Fault.invalid("策略、版本或凭证数量不合法");
        var row = current(actor);
        if (change.revision() != (row == null ? 0 : row.head())) throw Fault.conflict("请刷新凭证池后再保存");
        Map<String, Entry> old = new HashMap<>();
        if (row != null) row.config().entries().forEach(e -> old.put(e.id(), e));
        var next = new ArrayList<Entry>();
        var names = new HashSet<String>();
        var secrets = new HashSet<String>();
        for (var edit : change.entries()) {
            if (edit == null || edit.id() == null || !edit.id().matches("[a-z][a-z0-9._-]{0,63}") ||
                    !names.add(edit.id()) || edit.weight() < 1 || edit.weight() > 1000 || !groups.containsKey(edit.group()))
                throw Fault.invalid("请检查凭证标识、配额组和权重");
            var before = old.get(edit.id());
            String aad = scope(project, groups.get(edit.group()), edit.id());
            String value = edit.secret();
            String sealed;
            if (value == null || value.isEmpty()) {
                if (before == null || !before.group().equals(edit.group()))
                    throw Fault.invalid("新凭证或更换配额组必须填写密钥");
                sealed = before.sealed();
                value = vault.open(aad, sealed);
            } else {
                if (!value.matches("[!-~]{1,2048}")) throw Fault.invalid("密钥包含非法字符或超长");
                sealed = vault.seal(aad, value);
            }
            if (!secrets.add(value)) throw Fault.invalid("同一凭证不可重复配置");
            next.add(new Entry(edit.id(), edit.group(), edit.weight(), edit.enabled(), sealed));
        }
        var revision = new PoolRevision(next, change.strategy());
        return view(actor, registry.save(actor, Kind.MODEL_POOL, "project",
                new RegistryPort.Change<>(change.revision(), true, revision), PoolRevision.class));
    }

    private static String scope(String project, PoolProperties.Group group, String id) {
        return project + "/" + group.provider() + "/" + group.id() + "/" + id;
    }

    List<PoolProperties.Group> groups(String project, String provider) {
        return deployment.allowed(project).stream().filter(g -> g.provider().equals(provider)).toList();
    }

    String open(String project, PoolProperties.Group group, Entry entry) {
        return vault.open(scope(project, group, entry.id()), entry.sealed());
    }
}
