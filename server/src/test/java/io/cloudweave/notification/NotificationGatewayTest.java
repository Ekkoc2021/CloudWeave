package io.cloudweave.notification;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;
import io.cloudweave.notification.NotificationGateway.*;
import io.cloudweave.notification.NotificationSettings.Webhook;

import org.junit.jupiter.api.Test;

import java.net.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

class NotificationGatewayTest {
    private static final String PROJECT = "notify-a";
    private static final String KEY = UUID.randomUUID().toString();

    private static NotificationSettings settings(boolean local, Webhook... routes) {
        return new NotificationSettings(true, local, 4, 5, 3000, 90, List.of(routes));
    }

    @Test
    void rejectUntrustedNotificationContent() {
        Notifications.validate("NEW", "FLOW:" + UUID.randomUUID(), "round-1");
        Notifications.validate("UNASSIGNED", "TOOL:" + UUID.randomUUID(), "round-2");
        Notifications.validate("SLA_BREACH", "MCP:desk", "round-3");
        Notifications.validate("HANDOVER_REQUEST", "DUTY:" + UUID.randomUUID(), "ver:2");
        Notifications.validate("REMINDER", "MCP:line-query", "REMINDER:12");
        assertThrows(Fault.class, () -> Notifications.validate("text", "MCP:line", "valid"));
        assertThrows(Fault.class, () -> Notifications.validate("NEW", "TOOL:123", "valid"));
        assertThrows(Fault.class, () -> Notifications.validate("NEW", "MCP:abc", "url?token"));
        assertThrows(Fault.class, () -> Notifications.validate("NEW", "MCP:abc", "a".repeat(221)));
    }

    @Test
    void routeIsExplicitlyBoundAndRedacted() {
        var hook = new Webhook(PROJECT, URI.create("https://notify.example.invalid/route"), KEY);
        assertFalse(settings(false, hook).toString().contains(KEY));
        assertTrue(settings(false, hook).route("notify-b").isEmpty());
        assertTrue(
                new NotificationSettings(false, false, 4, 5, 1500, 90, List.of(hook))
                        .route(PROJECT)
                        .isEmpty());
        assertThrows(IllegalArgumentException.class, () -> settings(false, hook, hook));
        assertThrows(IllegalArgumentException.class, () -> settings(false));
        for (String url :
                List.of(
                        "https://other@invalid/route",
                        "https://invalid/route?token=x",
                        "https://invalid/../route",
                        "http://127.0.0.1/route",
                        "http://invalid/route",
                        "https://invalid/route#key",
                        "file:///route",
                        "https://invalid:0/route"))
            assertThrows(
                    IllegalArgumentException.class,
                    () -> settings(false, new Webhook(PROJECT, URI.create(url), KEY)));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        settings(
                                true,
                                new Webhook(PROJECT, URI.create("http://localhost/route"), KEY)));
    }

    @Test
    void retryOnlyOnTransientFailures() {
        for (int code : List.of(408, 425, 429, 500, 503))
            assertTrue(NotificationGateway.classify(code).retryable);
        for (int code : List.of(200, 202, 204, 301, 307, 400, 401, 403, 404, 409, 422))
            assertFalse(NotificationGateway.classify(code).retryable);
        var route =
                settings(false, new Webhook(PROJECT, URI.create("https://invalid/notify"), KEY));
        assertEquals(5, route.backoff(1));
        assertEquals(10, route.backoff(2));
        assertEquals(20, route.backoff(3));
    }

    @Test
    void loopbackWebhookReusesIdAndDoesNotFollowRedirects() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var url = "http://127.0.0.1:" + server.getAddress().getPort();
        var hook = new Webhook(PROJECT, URI.create(url + "/events"), KEY);
        var mapper = new ObjectMapper().findAndRegisterModules();
        mapper.disable(
                com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        var client = new NotificationGateway(new Json(mapper), settings(true, hook));
        var keys = new CopyOnWriteArrayList<String>();
        var inputs = new CopyOnWriteArrayList<byte[]>();
        var event =
                new Event(
                        UUID.randomUUID(),
                        PROJECT,
                        "u.seat",
                        "NEW",
                        "TOOL:" + UUID.randomUUID(),
                        Instant.now());
        server.createContext(
                "/",
                exchange -> {
                    try (exchange) {
                        var headers = exchange.getRequestHeaders();
                        if (!("Bearer " + KEY).equals(headers.getFirst("Authorization"))
                                || !"POST".equals(exchange.getRequestMethod())) {
                            exchange.sendResponseHeaders(401, -1);
                            return;
                        }
                        keys.add(headers.getFirst("Idempotency-Key"));
                        inputs.add(exchange.getRequestBody().readAllBytes());
                        if (keys.size() == 3)
                            exchange.getResponseHeaders().add("Location", url + "/unexpected");
                        exchange.sendResponseHeaders(
                                switch (keys.size()) {
                                    case 1 -> 503;
                                    case 2 -> 204;
                                    case 3 -> 307;
                                    default -> 400;
                                },
                                -1);
                    }
                });
        server.start();
        try {
            assertEquals(Outcome.TRANSIENT_HTTP, client.deliver(hook, event));
            assertEquals(Outcome.DELIVERED, client.deliver(hook, event));
            assertEquals(Outcome.REDIRECT, client.deliver(hook, event));
            assertEquals(Collections.nCopies(3, event.eventId().toString()), keys);
            assertEquals(3, inputs.size());
            assertArrayEquals(inputs.getFirst(), inputs.getLast());
            var payload = mapper.readTree(inputs.getFirst());
            assertEquals(6, payload.size());
            assertEquals(event.eventId().toString(), payload.path("eventId").asText());
            assertEquals("u.seat", payload.path("recipient").asText());
            assertFalse(payload.toString().contains(KEY));
            assertTrue(payload.path("createdAt").asText().endsWith("Z"));
        } finally {
            server.stop(0);
            client.close();
        }
    }
}
