package io.cloudweave.notification;

import io.cloudweave.common.Json;
import io.cloudweave.notification.NotificationSettings.Webhook;

import jakarta.annotation.PreDestroy;

import org.springframework.stereotype.Component;

import java.net.http.*;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.*;

/** A generic gateway must deduplicate on eventId, including after a timeout or manual redrive. */
@Component
final class NotificationGateway {
    record Event(
            UUID eventId,
            String project,
            String recipient,
            String kind,
            String ref,
            Instant createdAt) {}

    enum Outcome {
        DELIVERED(false),
        OBSOLETE(false),
        RECIPIENT_BLOCKED(false),
        ROUTE_CHANGED(false),
        REJECTED(false),
        REDIRECT(false),
        LEASE_EXHAUSTED(false),
        EXPIRED(false),
        TIMEOUT(true),
        TRANSIENT_HTTP(true),
        UNAVAILABLE(true);

        final boolean retryable;

        Outcome(boolean retryable) {
            this.retryable = retryable;
        }
    }

    private final Json json;
    private final int timeoutMs;
    private final HttpClient client;

    NotificationGateway(Json json, NotificationSettings settings) {
        this.json = json;
        this.timeoutMs = settings.timeoutMs();
        this.client =
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofMillis(timeoutMs))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .proxy(HttpClient.Builder.NO_PROXY)
                        .build();
    }

    Outcome deliver(Webhook hook, Event event) {
        if (!hook.project().equals(event.project())) return Outcome.ROUTE_CHANGED;
        var request =
                HttpRequest.newBuilder(hook.url())
                        .timeout(Duration.ofMillis(timeoutMs))
                        .header("Authorization", "Bearer " + hook.secret())
                        .header("Content-Type", "application/json")
                        .header("Idempotency-Key", event.eventId().toString())
                        .POST(HttpRequest.BodyPublishers.ofString(json.write(event)))
                        .build();
        var pending = client.sendAsync(request, HttpResponse.BodyHandlers.discarding());
        try {
            return classify(pending.get(timeoutMs, TimeUnit.MILLISECONDS).statusCode());
        } catch (TimeoutException timeout) {
            return Outcome.TIMEOUT;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Outcome.UNAVAILABLE;
        } catch (ExecutionException failure) {
            return failure.getCause() instanceof HttpTimeoutException
                    ? Outcome.TIMEOUT
                    : Outcome.UNAVAILABLE;
        } finally {
            if (!pending.isDone()) pending.cancel(true);
        }
    }

    static Outcome classify(int code) {
        if (code >= 200 && code < 300) return Outcome.DELIVERED;
        if (code >= 300 && code < 400) return Outcome.REDIRECT;
        if (code == 408 || code == 425 || code == 429 || code >= 500) return Outcome.TRANSIENT_HTTP;
        return Outcome.REJECTED;
    }

    @PreDestroy
    void close() {
        client.shutdownNow();
    }
}
