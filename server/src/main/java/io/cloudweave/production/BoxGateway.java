package io.cloudweave.production;

import io.cloudweave.common.*;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Deployment-owned endpoints. The model supplies neither code, endpoint, token nor options. */
@Component
@EnableConfigurationProperties(BoxGateway.Settings.class)
public final class BoxGateway {
    public static final Set<String> NAMES = Set.of("isolate_counts", "isolate_unique");

    @ConfigurationProperties("cw.isolation")
    public record Settings(List<Binding> boxes) {}

    public record Binding(String project, URI url, String token) {
        @Override
        public String toString() {
            return project;
        }
    }

    private final Map<String, Binding> endpoints = new HashMap<>();
    private final Json json;

    public BoxGateway(Settings config, Json json) {
        this.json = json;
        Set<URI> used = new HashSet<>();
        for (Binding b : config.boxes() == null ? List.<Binding>of() : config.boxes()) {
            var u = b.url();
            if (u == null
                    || u.getHost() == null
                    || u.getRawUserInfo() != null
                    || u.getQuery() != null
                    || u.getFragment() != null
                    || !"/execute".equals(u.getPath())
                    || !(u.getScheme().equals("https")
                            || u.getScheme().equals("http") && u.getHost().equals("127.0.0.1"))
                    || b.token() == null
                    || !b.token().matches("[A-Za-z0-9._~-]{32,192}")
                    || !used.add(u)
                    || endpoints.put(Json.key(b.project()), b) != null)
                throw new IllegalArgumentException("隔离端点、项目或凭据配置异常");
        }
    }

    public boolean registered(String project) {
        return endpoints.containsKey(project);
    }

    public String execute(String project, String name, String input) {
        var b = endpoints.get(project);
        if (b == null || !NAMES.contains(name)) throw Fault.forbidden();
        HttpURLConnection c = null;
        try {
            byte[] bytes =
                    json.write(Map.of("name", name, "text", input))
                            .getBytes(StandardCharsets.UTF_8);
            c = (HttpURLConnection) b.url().toURL().openConnection(Proxy.NO_PROXY);
            c.setConnectTimeout(2000);
            c.setReadTimeout(4000);
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(bytes.length);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Authorization", "Bearer " + b.token());
            c.setRequestProperty("X-Project", project);
            try (var out = c.getOutputStream()) {
                out.write(bytes);
            }
            int size = c.getContentLength();
            if (c.getResponseCode() != 200 || size < 1 || size > 65536) throw new IOException();
            try (var in = c.getInputStream()) {
                byte[] body = in.readNBytes(size);
                String answer = new String(body, StandardCharsets.UTF_8);
                if (body.length != size
                        || answer.isBlank()
                        || answer.length() > 16000
                        || answer.indexOf(0) >= 0) throw new IOException();
                return answer;
            }
        } catch (IOException ex) {
            throw new Fault(502, "BOX_UNAVAILABLE", "隔离工具未返回完整结果，已停止");
        } finally {
            if (c != null) c.disconnect();
        }
    }
}
