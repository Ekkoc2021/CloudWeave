package io.cloudweave.cluster;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("cw.rocket")
public record RocketSettings(boolean enabled, String nameserver, String prefix, boolean tls,
                             int attempts, int batch) {
    public RocketSettings {
        if (enabled && (nameserver == null || nameserver.isBlank()
                || prefix == null || !prefix.matches("[a-zA-Z0-9_-]{1,45}")))
            throw new IllegalArgumentException("Configure cw.rocket.nameserver and isolated prefix");
        if (attempts == 0) attempts = 8;
        if (batch == 0) batch = 10;
        if (attempts < 1 || attempts > 20 || batch < 1 || batch > 100)
            throw new IllegalArgumentException("Invalid RocketMQ attempts or batch");
    }

    String topic(JobSignal.Kind kind) {
        return prefix + "-" + kind.name().toLowerCase(java.util.Locale.ROOT);
    }
}
