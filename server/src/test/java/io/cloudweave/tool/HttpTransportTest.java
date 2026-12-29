package io.cloudweave.tool;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import io.cloudweave.common.*;
import io.cloudweave.tool.EnterpriseSettings.*;
import io.cloudweave.tool.HttpAttempt.Reason;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.*;

import javax.net.ssl.SSLHandshakeException;

@ExtendWith(OutputCaptureExtension.class)
class HttpTransportTest {
    private final Json json = new Json(new ObjectMapper());
    private final Queue<Integer> ports = new ConcurrentLinkedQueue<>();
    private final Queue<UUID> calls = new ConcurrentLinkedQueue<>();
    private final UUID run = UUID.randomUUID();
    private HttpServer server;
    private volatile int status = 200;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/lookup",
                exchange -> {
                    try (exchange) {
                        exchange.getRequestBody().readAllBytes();
                        ports.add(exchange.getRemoteAddress().getPort());
                        calls.add(
                                UUID.fromString(
                                        exchange.getRequestHeaders().getFirst(HttpAttempt.HEADER)));
                        if (status == 0) return;
                        byte[] body = "{\"data\":\"ok\",\"ignored\":\"private-answer\"}".getBytes();
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(status, body.length);
                        exchange.getResponseBody().write(body);
                    }
                });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private Runnable invocation(ConnectionMode mode, Runnable check) {
        var op =
                new Operation(
                        "alpha",
                        "orders",
                        "query",
                        "POST",
                        "http://127.0.0.1:" + server.getAddress().getPort(),
                        "/lookup",
                        "orderId",
                        Set.of("orderId"),
                        true,
                        "private-credential",
                        2500,
                        mode);
        var http = new HttpTools(new EnterpriseSettings(List.of(op), null, null), json);
        var schema =
                ContractSchema.parse(
                        """
{"type":"object","properties":{"orderId":{"type":"string"}},"required":["orderId"],"additionalProperties":false}
""");
        var binding =
                new McpSettings.Binding(
                        "alpha", op.alias(), "query", op.address(), "orderId", null);
        var target =
                new McpContracts.Target(
                        binding,
                        "query",
                        1024,
                        false,
                        http.verify(op, schema, "/data").contract(),
                        "orders");
        return () ->
                assertThat(
                                http.execute(
                                        run,
                                        target,
                                        ContractSchema.parse("{\"orderId\":\"private-id\"}"),
                                        check))
                        .isEqualTo("\"ok\"");
    }

    @ParameterizedTest
    @EnumSource(ConnectionMode.class)
    void connectionPolicyDoesNotReuseACallId(ConnectionMode mode) {
        var send = invocation(mode, () -> {});
        send.run();
        send.run();
        assertThat(calls).hasSize(2).doesNotContain(run).doesNotHaveDuplicates();
        assertThat(new HashSet<>(ports)).hasSize(mode == ConnectionMode.SHARED ? 1 : 2);
    }

    @ParameterizedTest
    @CsvSource({"429,RATE_LIMIT", "503,SERVER_ERROR", "0,EOF"})
    void noPostReplayOrRawError(int code, String expected, CapturedOutput output) {
        status = code;
        var send = invocation(null, () -> {});
        assertThatThrownBy(send::run)
                .isInstanceOfSatisfying(
                        Fault.class, f -> assertThat(f.code).isEqualTo("HTTP_UNAVAILABLE"));
        assertThat(calls).hasSize(1);
        assertThat(output.getAll())
                .contains(
                        "run=" + run,
                        "call=" + calls.peek(),
                        "reason=" + expected,
                        "mode=SHARED",
                        "status=" + code + " ")
                .doesNotContain("private-id", "private-credential", "private-answer", "/lookup");
    }

    @Test
    void checksBeforeSendingAndNoRetryOnRejection() {
        var denied =
                invocation(
                        ConnectionMode.ISOLATED,
                        () -> {
                            throw Fault.forbidden();
                        });
        assertThatThrownBy(denied::run).isInstanceOf(Fault.class);
        assertThat(calls).isEmpty();
        status = 403;
        var rejected = invocation(null, () -> {});
        assertThatThrownBy(rejected::run)
                .isInstanceOfSatisfying(
                        Fault.class, f -> assertThat(f.code).isEqualTo("HTTP_REJECTED"));
        assertThat(calls).hasSize(1);
    }

    @Test
    void typedFailuresWithoutMessageParsing() {
        assertThat(HttpAttempt.classify(new HttpConnectTimeoutException("x")))
                .isEqualTo(Reason.CONNECT_TIMEOUT);
        assertThat(HttpAttempt.classify(new TimeoutException())).isEqualTo(Reason.DEADLINE);
        assertThat(HttpAttempt.classify(new SSLHandshakeException("x"))).isEqualTo(Reason.TLS);
        assertThat(HttpAttempt.classify(new ConnectException())).isEqualTo(Reason.CONNECT);
        assertThat(
                        HttpAttempt.classify(
                                new ExecutionException(new IOException(new EOFException()))))
                .isEqualTo(Reason.EOF);
        assertThat(HttpAttempt.classify(new SocketException())).isEqualTo(Reason.SOCKET);
        assertThat(HttpAttempt.classify(new IOException())).isEqualTo(Reason.IO);
        assertThat(HttpAttempt.classify(new InterruptedException())).isEqualTo(Reason.INTERRUPTED);
        assertThat(HttpAttempt.classify(new CancellationException())).isEqualTo(Reason.CANCELLED);
    }
}
