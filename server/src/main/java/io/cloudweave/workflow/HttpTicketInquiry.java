package io.cloudweave.workflow;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;

import io.cloudweave.common.Fault;
import io.cloudweave.workflow.TicketInquirySettings.Protocol;

import jakarta.annotation.PreDestroy;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.Flow.Subscription;

/** Fixed-origin, bounded GET. Deliberately no dependency on the write adapter or outbox. */
@Component
final class HttpTicketInquiry implements TicketInquiryPort {
    private final TicketInquirySettings settings;
    private final ObjectReader reader;
    private final HttpClient client =
            HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(3))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .proxy(HttpClient.Builder.NO_PROXY)
                    .build();

    HttpTicketInquiry(TicketInquirySettings settings, ObjectMapper mapper) {
        this.settings = settings;
        reader =
                mapper.readerFor(JsonNode.class)
                        .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    public Optional<Snapshot> find(String project, String ticket) {
        var d =
                settings.destination(project)
                        .filter(b -> b.tickets().contains(ticket))
                        .orElseThrow(Fault::missing);
        var req =
                HttpRequest.newBuilder(URI.create(d.url() + "/" + ticket))
                        .GET()
                        .timeout(Duration.ofMillis(d.timeoutMs()))
                        .header("Accept", "application/json")
                        .header("Cache-Control", "no-store")
                        .header("Authorization", "Bearer " + d.token())
                        .build();
        var pending = client.sendAsync(req, info -> new ResponseLimit());
        try {
            var response = pending.get(d.timeoutMs(), TimeUnit.MILLISECONDS);
            if (response.statusCode() == 404) return Optional.empty();
            if (response.statusCode() != 200
                    || !response.headers()
                            .firstValue("Content-Type")
                            .orElse("")
                            .split(";", 2)[0]
                            .strip()
                            .equalsIgnoreCase("application/json"))
                throw TicketInquiryPort.unavailable();
            return Optional.of(decode(d.protocol(), ticket, response.body()));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw TicketInquiryPort.unavailable();
        } catch (ExecutionException | TimeoutException | IOException invalid) {
            throw TicketInquiryPort.unavailable();
        } finally {
            if (!pending.isDone()) pending.cancel(true);
        }
    }

    Snapshot decode(Protocol protocol, String ticket, byte[] body) throws IOException {
        JsonNode data = reader.readTree(body);
        if (data == null || !data.isObject()) throw TicketInquiryPort.unavailable();
        boolean nested = protocol == Protocol.ENVELOPE;
        if (nested) {
            if (!"OK".equals(data.path("code").textValue())) throw TicketInquiryPort.unavailable();
            data = data.path("data");
        }
        String id = data.path(nested ? "orderNo" : "ticket").textValue();
        JsonNode version = data.path(nested ? "revision" : "version");
        String state = data.path(nested ? "state" : "status").textValue();
        if (!ticket.equals(id)
                || !version.isIntegralNumber()
                || !version.canConvertToLong()
                || version.longValue() < 1
                || state == null) throw TicketInquiryPort.unavailable();
        try {
            return new Snapshot(id, version.longValue(), State.valueOf(state));
        } catch (IllegalArgumentException unknown) {
            throw TicketInquiryPort.unavailable();
        }
    }

    // Limit actual bytes, including chunked responses with no declared length.
    private static final class ResponseLimit implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> sink =
                HttpResponse.BodySubscribers.ofByteArray();
        private Subscription subscription;
        private int remaining = 8192;

        @Override
        public CompletionStage<byte[]> getBody() {
            return sink.getBody();
        }

        @Override
        public void onSubscribe(Subscription s) {
            subscription = s;
            sink.onSubscribe(s);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (var b : buffers) {
                if (b.remaining() > remaining) {
                    subscription.cancel();
                    sink.onError(new IOException("response limit"));
                    return;
                }
                remaining -= b.remaining();
            }
            sink.onNext(buffers);
        }

        @Override
        public void onError(Throwable failure) {
            sink.onError(failure);
        }

        @Override
        public void onComplete() {
            sink.onComplete();
        }
    }

    @PreDestroy
    void close() {
        client.shutdownNow();
    }
}
