package io.cloudweave.telemetry;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/** Entry, provider and worker timings. Trace, span and run ids are NEVER metric labels. */
@Component
public final class DomainTelemetry {
    private static final Logger LOG = LoggerFactory.getLogger(DomainTelemetry.class);
    private static final Set<String> DOMAINS =
            Set.of("runtime", "studio", "iam", "model", "knowledge", "tool", "evaluation");
    private static final Pattern ACTION = Pattern.compile("[a-z]{2,16}[.][a-z][a-zA-Z]{1,31}");
    private final String domain;
    private final MeterRegistry meters;
    private final double logSampleRate;

    public DomainTelemetry(@Value("${cw.domain}") String domain, MeterRegistry meters,
                           @Value("${cw.observability.log-sample-rate:0.05}") double rate) {
        if (!DOMAINS.contains(domain) || !(0 <= rate && rate <= 1)) {
            throw new IllegalArgumentException("Invalid telemetry domain or log sample rate");
        }
        this.domain = domain;
        this.meters = meters;
        this.logSampleRate = rate;
    }

    /** No active scope is represented by an absent proto3 string, compatible with old senders. */
    public static String carrier() {
        return TraceContext.current();
    }

    public Span rpc(String action, String peer, String signedParent) {
        return new Span("rpc", DOMAINS.contains(peer) ? peer : "unknown",
                TraceContext.create(signedParent, null, logSampleRate, true),
                ACTION.matcher(action).matches() ? action : "unknown");
    }

    Span http(String incoming, String requestId) {
        return new Span("http", "edge", TraceContext.create(incoming, requestId, logSampleRate, false), "unmapped");
    }

    Span worker(UUID run) {
        // Queue claims may cross processes. The run UUID links this new trace to the accepting request.
        var span = new Span("worker", "queue", TraceContext.create(null, null, logSampleRate, false), "run.execute");
        span.link(run);
        return span;
    }

    /** A model can return a terminal error envelope on a successful transport. */
    public interface BusinessStatus {
        int telemetryStatus();
    }

    public final class Span implements AutoCloseable {
        private final String kind;
        private final String peer;
        private final TraceContext context;
        private final long startedMs = System.currentTimeMillis();
        private final long start = System.nanoTime();
        private final AtomicBoolean complete = new AtomicBoolean();
        private final TraceContext.Scope scope;
        private String operation;
        private UUID run;

        private Span(String kind, String peer, TraceContext context, String operation) {
            this.kind = kind;
            this.peer = peer;
            this.context = context;
            this.operation = operation;
            scope = context.activate();
        }

        public void link(UUID id) {
            this.run = id;
        }

        String header() { return context.header(); }
        String traceId() { return context.traceId(); }
        TraceContext context() { return context; }
        void route(String operation) { this.operation = operation; }

        @Override
        public void close() {
            // Must run on the initiating thread. Async completion may happen on a different one.
            scope.close();
        }

        public void finish(int code) {
            if (!complete.compareAndSet(false, true)) return;
            long elapsed = System.nanoTime() - start;
            int status = code >= 100 && code <= 599 ? code : 500;
            String outcome = status >= 500 ? "error" : status >= 400 ? "rejected" : "ok";
            try {
                meters.timer("cw.domain.duration", "domain", domain, "kind", kind,
                        "operation", operation, "peer", peer, "outcome", outcome)
                        .record(elapsed, TimeUnit.NANOSECONDS);
                if (context.sampled() || status >= 500) {
                    // Only verified names, canonical route templates, generated IDs and scalar timings.
                    LOG.info("cw_span {\"domain\":\"{}\",\"kind\":\"{}\",\"operation\":\"{}\",\"peer\":\"{}\","
                                    + "\"traceId\":\"{}\",\"spanId\":\"{}\",\"parent\":\"{}\",\"runId\":\"{}\","
                                    + "\"startMs\":{},\"durationUs\":{},\"status\":{}}",
                            domain, kind, operation, peer, context.traceId(), context.spanId(), context.parentId(),
                            run == null ? "" : run, startedMs, elapsed / 1_000, status);
                }
            } catch (RuntimeException ignored) {
                // An unavailable meter registry or appender cannot change a business result.
            }
        }
    }
}
