package io.cloudweave.cluster;

import org.springframework.core.env.Environment;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

public final class NodeRoles {
    public enum Role { API, CONSOLE, RUN, INGEST, EVAL, WORKFLOW, OPERATIONS }
    public enum Lane { ALL, ONLINE, ASSESSMENT }

    private final Set<Role> enabled;
    private final Lane lane;

    public NodeRoles(Environment env) {
        this(env.getRequiredProperty("cw.node.roles"), env.getProperty("cw.node.lane", Lane.class, Lane.ALL));
    }

    NodeRoles(String configured, Lane lane) {
        var names = configured.strip().toUpperCase(Locale.ROOT);
        var roles = EnumSet.noneOf(Role.class);
        if (names.isEmpty()) throw new IllegalArgumentException("Configure CW_NODE_ROLES for this cluster member");
        Arrays.stream(names.split(",", -1)).map(String::strip).map(Role::valueOf).forEach(roles::add);
        if (lane != Lane.ALL && !roles.contains(Role.RUN))
            throw new IllegalArgumentException("cw.node.lane requires RUN");
        this.enabled = Set.copyOf(roles);
        this.lane = lane;
    }

    public boolean has(Role role) { return enabled.contains(role); }
    public Lane lane() { return lane; }
    public Set<Role> enabled() { return enabled; }

    boolean permits(String path) {
        if (path.equals("/actuator/health") || path.startsWith("/actuator/health/")) return true;
        // The operator targets an individual API process, never an arbitrary console replica.
        // Drain still enforces an explicitly configured operator project and a fresh owner.
        if (path.equals("/admin/instance") || path.equals("/admin/instance/runtime"))
            return has(Role.API) || has(Role.CONSOLE);
        if (path.equals("/v1") || path.startsWith("/v1/")) return has(Role.API);
        return has(Role.CONSOLE);
    }
}
