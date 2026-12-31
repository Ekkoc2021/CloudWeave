package io.cloudweave.context;

import com.fasterxml.jackson.databind.JsonNode;

import io.cloudweave.common.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

/** Session API only. No commit, no automatic extraction, no user-supplied URLs. */
@Component
class VikingClient {
    record Entry(String role, String content) {}

    static final class Failure extends RuntimeException {
        final String reason;

        Failure(String reason) {
            super(reason);
            this.reason = reason;
        }
    }

    private final HttpClient http =
            HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(2))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
    private final Json json;
    private final String endpoint, key, project;

    VikingClient(
            Json json,
            @Value("${cw.viking.url:}") String endpoint,
            @Value("${cw.viking.key:}") String key,
            @Value("${cw.viking.projects:}") String project) {
        this.json = json;
        this.key = key;
        this.project = project;
        this.endpoint = endpoint.replaceFirst("/$", "");
        if (!endpoint.isBlank()) {
            var uri = URI.create(endpoint);
            if (uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getQuery() != null
                    || uri.getFragment() != null
                    || !Set.of("", "/").contains(uri.getPath())
                    || !(uri.getScheme().equals("https")
                            || ("http".equals(uri.getScheme())
                                    && "127.0.0.1".equals(uri.getHost()))))
                throw new IllegalStateException("OpenViking 仅支持 HTTPS 或本机回环地址");
            Json.key(project);
        }
    }

    boolean allowed(String name) {
        return !endpoint.isEmpty() && !key.isBlank() && project.equals(name);
    }

    void check(String project) {
        if (!allowed(project)) throw new Fault(503, "VIKING_DISABLED", "当前项目未启用影子读取");
    }

    String endpoint() {
        return endpoint;
    }

    void compare(UUID id, List<Entry> entries, int budget, long deadline, Runnable guard) {
        var name = "cw" + id.toString().replace("-", "");
        var path = "/" + name;
        var created = call("POST", "", Map.of("session_id", name), deadline);
        if (!name.equals(created.path("session_id").asText())
                || !created.path("auto_commit_policy").isNull()) throw new Failure("UNSAFE_CONFIG");
        guard.run();
        var appended =
                call("POST", path + "/messages/batch", Map.of("messages", entries), deadline);
        if (!name.equals(appended.path("session_id").asText())
                || appended.path("added").asInt(-1) != entries.size()
                || appended.path("message_count").asInt(-1) != entries.size())
            throw new Failure("MISMATCH");
        var page = call("GET", path + "/context?token_budget=" + budget, null, deadline);
        if (!matches(page, entries)) throw new Failure("MISMATCH");
    }

    static boolean matches(JsonNode page, List<Entry> entries) {
        var rows = page.path("messages");
        if (!rows.isArray()
                || rows.size() != entries.size()
                || !page.path("latest_archive_overview").asText("").isEmpty()
                || page.path("pre_archive_abstracts").size() > 0) return false;
        for (int i = 0; i < entries.size(); i++) {
            var item = rows.get(i);
            var parts = item.path("parts");
            var entry = entries.get(i);
            if (!item.path("role").asText().equals(entry.role())
                    || !parts.isArray()
                    || parts.size() != 1
                    || !"text".equals(parts.get(0).path("type").asText())
                    || !entry.content().equals(parts.get(0).path("text").textValue())) return false;
        }
        return true;
    }

    boolean erase(UUID id, long deadline) {
        try {
            String name = "cw" + id.toString().replace("-", "");
            var deleted = call("DELETE", "/" + name, null, deadline);
            return deleted.isMissingNode() || name.equals(deleted.path("session_id").asText());
        } catch (Failure ex) {
            return false;
        }
    }

    private JsonNode call(String method, String path, Object body, long deadline) {
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0) throw new Failure("TIMEOUT");
        var request =
                HttpRequest.newBuilder(URI.create(endpoint + "/api/v1/sessions" + path))
                        .timeout(Duration.ofNanos(nanos))
                        .header("X-API-Key", key)
                        .header("Content-Type", "application/json")
                        .method(
                                method,
                                body == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofString(json.write(body)))
                        .build();
        try {
            var r = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (r.statusCode() == 404
                    && method.equals("DELETE")
                    && "NOT_FOUND"
                            .equals(
                                    json.mapper()
                                            .readTree(r.body())
                                            .path("error")
                                            .path("code")
                                            .asText())) return json.mapper().missingNode();
            if (r.statusCode() == 401 || r.statusCode() == 403) throw new Failure("AUTH");
            if (r.statusCode() != 200) throw new Failure("UNAVAILABLE");
            if (r.body().length > 262144) throw new Failure("PROTOCOL");
            var root = json.mapper().readTree(r.body());
            if (!"ok".equals(root.path("status").asText()) || !root.path("result").isObject())
                throw new Failure("PROTOCOL");
            return root.get("result");
        } catch (HttpTimeoutException ex) {
            throw new Failure("TIMEOUT");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new Fault(409, "RUN_STOPPED", "已中止影子读取");
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new Failure("PROTOCOL");
        } catch (IOException ex) {
            throw new Failure("UNAVAILABLE");
        }
    }
}
