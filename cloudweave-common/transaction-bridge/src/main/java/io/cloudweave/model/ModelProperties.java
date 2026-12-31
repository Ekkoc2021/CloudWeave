package io.cloudweave.model;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("cw.model")
public record ModelProperties(
        String chatName,
        String chatKey,
        String chatUrl,
        String embedName,
        String embedKey,
        String embedUrl) {
    @Override
    public String toString() {
        return "Configured models [credentials withheld]";
    }
}
