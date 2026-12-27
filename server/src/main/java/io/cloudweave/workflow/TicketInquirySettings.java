package io.cloudweave.workflow;

import io.cloudweave.common.Json;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.net.URI;
import java.util.*;
import java.util.regex.Pattern;

@ConfigurationProperties("cw.inquiries")
record TicketInquirySettings(List<Destination> destinations) {
    static final Pattern NUMBER = Pattern.compile("WO-[A-Z0-9-]{1,60}");

    enum Protocol {
        DIRECT,
        ENVELOPE
    }

    record Destination(
            String project,
            URI url,
            String token,
            Set<String> tickets,
            Protocol protocol,
            @DefaultValue("1500") int timeoutMs,
            @DefaultValue("2") int parallelism,
            @DefaultValue("3") int threshold,
            @DefaultValue("20") int cooldownSeconds) {
        Destination {
            Json.key(project);
            if (url == null
                    || url.getHost() == null
                    || url.getRawUserInfo() != null
                    || url.getRawQuery() != null
                    || url.getRawFragment() != null
                    || !url.getRawPath().matches("(/[a-zA-Z0-9_-]+)+")
                    || !("https".equals(url.getScheme())
                            || ("http".equals(url.getScheme())
                                    && "127.0.0.1".equals(url.getHost())))
                    || url.getPort() == 0
                    || url.getPort() > 65535
                    || token == null
                    || !token.matches("[A-Za-z0-9._~-]{32,192}")
                    || tickets == null
                    || tickets.isEmpty()
                    || tickets.size() > 500
                    || tickets.stream().anyMatch(x -> x == null || !NUMBER.matcher(x).matches())
                    || protocol == null
                    || timeoutMs < 200
                    || timeoutMs > 5000
                    || parallelism < 1
                    || parallelism > 8
                    || threshold < 1
                    || threshold > 10
                    || cooldownSeconds < 1
                    || cooldownSeconds > 300)
                throw new IllegalArgumentException("请核对工单只读查证的固定地址、凭据、试点清单和上限");
            tickets = Set.copyOf(tickets);
        }

        @Override
        public String toString() {
            return project + "/" + protocol;
        }
    }

    TicketInquirySettings {
        destinations = destinations == null ? List.of() : List.copyOf(destinations);
        var projects = new HashSet<String>();
        var endpoints = new HashSet<URI>();
        for (var dest : destinations)
            if (!projects.add(dest.project()) || !endpoints.add(dest.url()))
                throw new IllegalArgumentException("只读查证的项目和地址必须唯一");
    }

    Optional<Destination> destination(String project) {
        return destinations.stream().filter(d -> d.project().equals(project)).findFirst();
    }
}
