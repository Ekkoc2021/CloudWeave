package io.cloudweave.notification;

import io.cloudweave.common.Json;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Operators own destinations. No API can supply a destination, token or template. */
@ConfigurationProperties("cw.notifications")
record NotificationSettings(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("false") boolean allowLoopback,
        @DefaultValue("4") int maxAttempts,
        @DefaultValue("5") int retrySeconds,
        @DefaultValue("1500") int timeoutMs,
        @DefaultValue("90") int retentionDays,
        List<Webhook> webhooks) {

    record Webhook(String project, URI url, String secret) {
        Webhook {
            Json.key(project);
            if (url == null
                    || url.getHost() == null
                    || url.toASCIIString().length() > 512
                    || url.getRawUserInfo() != null
                    || url.getRawQuery() != null
                    || url.getRawFragment() != null
                    || !url.getRawPath().matches("(/[a-zA-Z0-9_-]+)+")
                    || url.getPort() == 0
                    || url.getPort() > 65535
                    || secret == null
                    || !secret.matches("[A-Za-z0-9._~-]{32,192}"))
                throw new IllegalArgumentException("请核对通知地址、项目和独立网关凭据");
        }

        // Pin each event to its configured route. Do not store URLs or tokens with messages.
        String routeId() {
            try {
                var bytes = url.toASCIIString().getBytes(StandardCharsets.US_ASCII);
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException("Missing standard digest provider", impossible);
            }
        }

        @Override
        public String toString() {
            return "Webhook[" + project + "]";
        }
    }

    NotificationSettings {
        webhooks = webhooks == null ? List.of() : List.copyOf(webhooks);
        if ((enabled && webhooks.isEmpty())
                || maxAttempts < 1
                || maxAttempts > 10
                || retrySeconds < 1
                || retrySeconds > 300
                || timeoutMs < 200
                || timeoutMs > 5000
                || retentionDays < 1
                || retentionDays > 365) throw new IllegalArgumentException("请配置通知网关并核对超时、重试及保留天数");
        var projects = new HashSet<String>();
        for (var hook : webhooks) {
            if (!projects.add(hook.project())) throw new IllegalArgumentException("每个项目只能绑定一个通知网关");
            var url = hook.url();
            if (!"https".equals(url.getScheme())
                    && !(allowLoopback
                            && "http".equals(url.getScheme())
                            && "127.0.0.1".equals(url.getHost())))
                throw new IllegalArgumentException("通知网关要求固定 HTTPS 地址");
        }
    }

    Optional<Webhook> route(String project) {
        if (!enabled) return Optional.empty();
        return webhooks.stream().filter(h -> h.project().equals(project)).findFirst();
    }

    int backoff(int cycleAttempt) {
        return Math.min(3600, retrySeconds << Math.min(9, Math.max(0, cycleAttempt - 1)));
    }
}
