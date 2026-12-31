package io.cloudweave.telemetry;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.cloudweave.common.Fault;
import io.cloudweave.transport.Channel;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerMapping;

import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

class TelemetryTest {
    private static final String TRACE_ID = "6d21aa9b77ae4b19a1b54287b4ceddab";
    private static final String PARENT = "00-" + TRACE_ID + "-50c981de664d8ab2-01";
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final DomainTelemetry telemetry = new DomainTelemetry("runtime", registry, 1.0);
    private final ObjectMapper mapper = new ObjectMapper();
    private final Logger logger = (Logger) LoggerFactory.getLogger(DomainTelemetry.class);
    private final ListAppender<ILoggingEvent> records = new ListAppender<>();

    @BeforeEach
    void attach() {
        records.start();
        logger.addAppender(records);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(records);
        records.stop();
        registry.close();
        assertThat(DomainTelemetry.carrier()).isEmpty();
    }

    private JsonNode event(int index) throws Exception {
        return mapper.readTree(records.list.get(index).getFormattedMessage().substring("cw_span ".length()));
    }

    private Channel channel() throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var encode = Base64.getEncoder();
        return new Channel(new MockEnvironment().withProperty("cw.domain", "runtime")
                .withProperty("cw.rpc.private", encode.encodeToString(pair.getPrivate().getEncoded()))
                .withProperty("cw.rpc.peers", "runtime=" + encode.encodeToString(pair.getPublic().getEncoded())),
                mapper, telemetry);
    }

    @Test
    void aRequestLinksTwoSignedCallsWithoutCapturingBearerOrArguments() throws Exception {
        var channel = channel();
        var request = new MockHttpServletRequest("POST", "/v1/agents/private-id/runs");
        request.addHeader("traceparent", PARENT);
        request.addHeader("Authorization", "Bearer private-key");
        request.setQueryString("token=private-query");
        var response = new MockHttpServletResponse();
        UUID run = UUID.randomUUID();
        new TraceHttp(telemetry).doFilter(request, response, (req, res) -> {
            String http = DomainTelemetry.carrier();
            var outer = channel.request("studio.version", "private-prompt");
            var result = channel.serve(outer, "studio.version", Set.of("runtime"), String.class, value -> {
                var inner = channel.request("iam.resolve", value);
                return channel.read(channel.serve(inner, "iam.resolve", Set.of("runtime"),
                        String.class, Function.identity()), String.class);
            });
            assertThat(channel.read(result, String.class)).isEqualTo("private-prompt");
            assertThat(DomainTelemetry.carrier()).isEqualTo(http);
            req.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/v1/agents/{key}/runs");
            response.setHeader("Location", "/v1/runs/" + run);
            response.setStatus(202);
        });
        assertThat(response.getHeader("X-Trace-ID")).isEqualTo(TRACE_ID);
        assertThat(records.list).hasSize(3);
        assertThat(event(0).get("parent")).isEqualTo(event(1).get("spanId"));
        assertThat(event(1).get("parent")).isEqualTo(event(2).get("spanId"));
        assertThat(event(2).get("parent").asText()).isEqualTo("50c981de664d8ab2");
        assertThat(event(2).get("runId").asText()).isEqualTo(run.toString());
        assertThat(event(2).get("operation").asText()).startsWith("POST /v1/agents/{");
        records.list.forEach(line -> assertThat(line.getFormattedMessage()).contains(TRACE_ID)
                .doesNotContain("private-", "Bearer", "token="));
        assertThat(registry.getMeters()).hasSize(3);
        registry.getMeters().forEach(m -> assertThat(m.getId().toString()).doesNotContain(run.toString(),
                TRACE_ID, "private-", "Bearer", "token="));
    }

    @Test
    void rejectedModifiedParentCannotJoinChosenTraceAndDoesNotPoisonValidRetry() throws Exception {
        var channel = channel();
        var request = channel.request("iam.resolve", "member");
        var invalid = request.toBuilder().setTraceparent(PARENT).build();
        var denied = channel.serve(invalid, "iam.resolve", Set.of("runtime"), String.class, Function.identity());
        assertThat(denied.getStatus()).isEqualTo(403);
        assertThat(event(0).get("traceId").asText()).isNotEqualTo(TRACE_ID);
        assertThat(event(0).get("peer").asText()).isEqualTo("unknown");
        assertThat(request.getTraceparent()).isEmpty();
        assertThat(channel.serve(request, "iam.resolve", Set.of("runtime"), String.class,
                Function.identity()).getStatus()).isEqualTo(200);
    }

    @Test
    void invalidParentsNeverProduceZeroIdentifiersOrLogUntrustedInput() {
        for (String bad : new String[]{"secret", PARENT.toUpperCase(), PARENT.replace(TRACE_ID, "0".repeat(32)),
                PARENT.replace("50c981de664d8ab2", "0".repeat(16)), PARENT + "\n"}) {
            try (var span = telemetry.http(bad, "0".repeat(32))) {
                assertThat(span.traceId()).isNotIn(TRACE_ID, "0".repeat(32));
                assertThat(span.header()).matches("00-[0-9a-f]{32}-[0-9a-f]{16}-01");
            }
        }
        try (var span = telemetry.http(null, TRACE_ID)) {
            assertThat(span.traceId()).isEqualTo(TRACE_ID);
        }
    }

    @Test
    void asyncCompletionClosesScopeNowButAccountsOnlyWhenWriterFinishes() throws Exception {
        var request = new MockHttpServletRequest("GET", "/private-path");
        request.setAsyncSupported(true);
        var response = new MockHttpServletResponse();
        new TraceHttp(telemetry).doFilter(request, response, (req, res) -> req.startAsync(req, res));
        assertThat(DomainTelemetry.carrier()).isEmpty();
        assertThat(records.list).isEmpty();
        response.setStatus(504);
        request.getAsyncContext().complete();
        assertThat(records.list).hasSize(1);
        assertThat(event(0).get("operation").asText()).isEqualTo("unmapped");
        assertThat(event(0).get("status").asInt()).isEqualTo(504);
    }

    @Test
    void modelTerminalFailureIsObservableWithoutChangingTheWireStatus() throws Exception {
        var channel = channel();
        var request = channel.request("model.generate", "secret");
        var reply = channel.serve(request, "model.generate", Set.of("runtime"), String.class,
                ignored -> new Failed(false));
        assertThat(reply.getStatus()).isEqualTo(200);
        assertThat(event(0).get("status").asInt()).isEqualTo(502);
    }

    record Failed(boolean ok) implements DomainTelemetry.BusinessStatus {
        @Override public int telemetryStatus() { return 502; }
    }

    @Test
    void workerLinksRunAndRestoresPreviousContextOnError() throws Exception {
        var observations = ObservationRegistry.create();
        observations.observationConfig().observationHandler(new WorkerTrace(telemetry));
        UUID run = UUID.randomUUID();
        try (var outer = telemetry.http(PARENT, null)) {
            var observation = Observation.createNotStarted("cw.worker.run", observations)
                    .highCardinalityKeyValue("cw.run.id", run.toString()).start();
            assertThat(DomainTelemetry.carrier()).isNotEqualTo(outer.header());
            observation.error(Fault.forbidden()).stop();
            assertThat(DomainTelemetry.carrier()).isEqualTo(outer.header());
        }
        assertThat(event(0).get("runId").asText()).isEqualTo(run.toString());
        assertThat(event(0).get("status").asInt()).isEqualTo(403);
    }

    @Test
    void publicSamplingIsCappedAndTrustedRpcKeepsTheDecision() {
        var quiet = new DomainTelemetry("runtime", registry, 0);
        try (var span = quiet.http(PARENT, null)) {
            assertThat(span.header()).endsWith("-00");
            span.finish(200);
        }
        try (var span = telemetry.http(PARENT.substring(0, 54) + "0", null)) {
            assertThat(span.header()).endsWith("-00");
            span.finish(202);
        }
        assertThat(records.list).isEmpty();
        try (var span = quiet.rpc("model.generate", "runtime", PARENT)) {
            assertThat(span.header()).endsWith("-01");
            span.finish(200);
        }
        assertThat(records.list).hasSize(1);
    }

    @Test
    void samplingNeverDropsMetricsAndErrorsAreKeptOnce() {
        var quiet = new DomainTelemetry("runtime", registry, 0);
        try (var span = quiet.http(null, null)) { span.finish(200); }
        try (var span = quiet.http(null, null)) { span.finish(500); span.finish(200); }
        assertThat(records.list).hasSize(1);
        assertThat(registry.get("cw.domain.duration").tag("outcome", "ok").timer().count()).isOne();
        assertThat(registry.get("cw.domain.duration").tag("outcome", "error").timer().count()).isOne();
    }
}
