package io.cloudweave.workflow;

import io.cloudweave.common.*;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** One deployment-owned destination per project. No redirects or automatic write retries. */
@Component
final class TicketGateway {
    @ConfigurationProperties("cw.tickets")
    record Settings(List<Binding> destinations) {}

    record Binding(String project, URI url, String token) {
        @Override
        public String toString() {
            return project;
        }
    }

    enum Method {
        APPLY,
        STATUS,
        UNDO
    }

    enum Outcome {
        APPLIED,
        COMPENSATED,
        REJECTED,
        UNKNOWN
    }

    private final Map<String, Binding> destinations = new HashMap<>();
    private final Json json;

    TicketGateway(Settings settings, Json json) {
        this.json = json;
        Set<URI> seen = new HashSet<>();
        for (var binding :
                settings.destinations() == null ? List.<Binding>of() : settings.destinations()) {
            var uri = binding.url();
            if (uri == null
                    || uri.getHost() == null
                    || uri.getRawUserInfo() != null
                    || uri.getQuery() != null
                    || uri.getFragment() != null
                    || !"/tickets".equals(uri.getRawPath())
                    || !("https".equals(uri.getScheme())
                            || "http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost()))
                    || binding.token() == null
                    || !binding.token().matches("[A-Za-z0-9._~-]{32,192}")
                    || !seen.add(uri)
                    || destinations.put(Json.key(binding.project()), binding) != null)
                throw new IllegalArgumentException("请检查工单端点、项目或凭据");
        }
    }

    String endpoint(String project) {
        var binding = destinations.get(project);
        if (binding == null) throw Fault.conflict("项目未配置派单服务");
        return binding.url().toString();
    }

    record Receipt(UUID id, String ticket, long version, Outcome status) {}

    Outcome request(String project, UUID id, String ticket, long version, Method method) {
        HttpURLConnection connection = null;
        try {
            var binding = destinations.get(project);
            var url =
                    URI.create(binding.url() + "/" + id + (method == Method.UNDO ? "/undo" : ""))
                            .toURL();
            connection = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(1200);
            connection.setReadTimeout(2000);
            connection.setRequestProperty("Authorization", "Bearer " + binding.token());
            if (method != Method.STATUS) {
                byte[] bytes =
                        json.write(Map.of("ticket", ticket, "version", version))
                                .getBytes(StandardCharsets.UTF_8);
                connection.setRequestMethod("POST");
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setRequestProperty(
                        "Idempotency-Key", id + (method == Method.UNDO ? ":undo" : ""));
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(bytes.length);
                try (var out = connection.getOutputStream()) {
                    out.write(bytes);
                }
            }
            if (connection.getResponseCode() != 200) return Outcome.UNKNOWN;
            try (var in = connection.getInputStream()) {
                byte[] bytes = in.readNBytes(1025);
                if (bytes.length > 1024) return Outcome.UNKNOWN;
                var r = json.read(new String(bytes, StandardCharsets.UTF_8), Receipt.class);
                if (id.equals(r.id)
                        && ticket.equals(r.ticket)
                        && version == r.version
                        && r.status != null) return r.status;
            }
        } catch (Exception unavailable) {
            return Outcome.UNKNOWN;
        } finally {
            if (connection != null) connection.disconnect();
        }
        return Outcome.UNKNOWN;
    }
}
