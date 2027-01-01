package io.cloudweave.model;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.*;

/** Deployment-owned quota ceilings. Each vendor entitlement has one global id, even across tenants. */
@ConfigurationProperties("cw.model-pools")
public record PoolProperties(String vaultKey, List<Group> groups) {
    public record Group(String id, String provider, Set<String> projects, int concurrent, int rpm,
                        int tpm, int leaseSeconds, int projectCap, int onlineReserve) {
        public Group {
            projects = Set.copyOf(projects);
            if (id == null || !id.matches("[a-z][a-z0-9._-]{0,63}") ||
                    provider == null || !provider.matches("[a-z][a-z0-9._-]{0,63}") ||
                    projects.isEmpty() || projects.stream().anyMatch(String::isBlank) ||
                    concurrent < 1 || concurrent > 100000 || rpm < 1 || rpm > 1000000 ||
                    tpm < 1 || tpm > 2000000000 || leaseSeconds < 3 || leaseSeconds > 3600 ||
                    projectCap < 0 || projectCap > concurrent || onlineReserve < 0 || onlineReserve > concurrent)
                throw new IllegalArgumentException("Invalid model quota group");
        }
    }

    public PoolProperties {
        groups = groups == null ? List.of() : List.copyOf(groups);
        if (groups.size() > 128 || groups.stream().map(Group::id).distinct().count() != groups.size())
            throw new IllegalArgumentException("Invalid or duplicate model quota groups");
    }

    List<Group> allowed(String project) {
        return groups.stream().filter(g -> g.projects().contains(project)).toList();
    }

    boolean manages(String project, String provider) {
        return groups.stream().anyMatch(g -> g.provider().equals(provider) && g.projects().contains(project));
    }

    @Override public String toString() { return "PoolProperties[redacted]"; }
}
