package io.cloudweave.identity;

import io.cloudweave.common.Json;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.server.resource.introspection.BadOpaqueTokenException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

@ConfigurationProperties("cw")
public class Access {
    public record Client(
            String project,
            String client,
            String user,
            String token,
            boolean admin,
            Set<String> agents,
            Set<String> knowledge) {
        @Override
        public String toString() {
            return project + "/" + client;
        }
    }

    private final Map<String, Actor> configured = new HashMap<>();

    public Access(List<Client> clients) {
        for (Client c : clients) {
            if (c.token() == null || c.token().isBlank()) continue;
            if (c.token().startsWith("cw8_")
                    || c.client().matches("[md]\\..*")
                    || !c.token().matches("[A-Za-z0-9._~-]{32,192}"))
                throw new IllegalStateException("Invalid service token format");
            var actor =
                    new Actor(
                            Json.key(c.project()),
                            Json.key(c.client()),
                            Json.key(c.user()),
                            c.admin(),
                            c.agents() == null ? Set.of() : Set.copyOf(c.agents()),
                            c.knowledge() == null ? Set.of() : Set.copyOf(c.knowledge()));
            if (configured.values().stream()
                            .anyMatch(
                                    a ->
                                            a.project().equals(actor.project())
                                                    && a.user().equals(actor.user())
                                                    && a.client().equals(actor.client()))
                    || configured.putIfAbsent(c.token(), actor) != null) {
                throw new IllegalStateException("Duplicate service credential or identity");
            }
        }
    }

    boolean matchesCredential(String value) {
        return configured.containsKey(value);
    }

    Set<String> projects() {
        return configured.values().stream()
                .map(Actor::project)
                .collect(java.util.stream.Collectors.toSet());
    }

    public boolean reserved(String project, String user) {
        return configured.values().stream()
                .anyMatch(a -> a.project().equals(project) && a.user().equals(user));
    }

    OAuth2AuthenticatedPrincipal authenticate(String token) {
        byte[] supplied = token.getBytes(StandardCharsets.UTF_8);
        for (var entry : configured.entrySet()) {
            if (MessageDigest.isEqual(entry.getKey().getBytes(StandardCharsets.UTF_8), supplied)) {
                var actor = entry.getValue();
                return new DefaultOAuth2AuthenticatedPrincipal(
                        actor.user(), Map.of("actor", actor), List.of());
            }
        }
        throw new BadOpaqueTokenException("Invalid token");
    }

    public Actor resolve(String project, String client, String user) {
        return configured.values().stream()
                .filter(
                        a ->
                                a.project().equals(project)
                                        && a.client().equals(client)
                                        && a.user().equals(user))
                .findFirst()
                .orElseThrow(io.cloudweave.common.Fault::forbidden);
    }
}
