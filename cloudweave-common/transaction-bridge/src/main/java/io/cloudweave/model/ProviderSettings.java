package io.cloudweave.model;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.*;

@ConfigurationProperties("cw.inference")
public record ProviderSettings(List<Backend> backends, boolean allowLoopback) {
    public ProviderSettings {
        backends = backends == null ? List.of() : List.copyOf(backends);
    }

    public record Backend(
            String project,
            String alias,
            ModelProfile.Kind kind,
            String url,
            String key,
            Set<String> allowedModels) {
        @Override
        public String toString() {
            return project + "/" + alias;
        }
    }
}
