package io.cloudweave.tool;

import io.cloudweave.common.Fault;
import io.cloudweave.tool.EnterpriseSettings.ConnectionMode;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.net.ssl.SSLException;

/** One outbound attempt. Do not log origin, parameters, credentials, response or exception text. */
final class HttpAttempt {
    private static final Logger LOG = LoggerFactory.getLogger(HttpAttempt.class);
    static final String HEADER = "X-CloudWeave-Call";

    enum Reason {
        RATE_LIMIT,
        SERVER_ERROR,
        CONNECT_TIMEOUT,
        DEADLINE,
        TLS,
        CONNECT,
        EOF,
        SOCKET,
        INTERRUPTED,
        CANCELLED,
        IO,
        OTHER
    }

    private final UUID run;
    private final UUID call = UUID.randomUUID();
    private final long start = System.nanoTime();
    private volatile long headersMs = -1;
    private volatile int status;

    HttpAttempt(UUID run) {
        this.run = run;
    }

    String callId() {
        return call.toString();
    }

    void headers(int code) {
        headersMs = elapsed();
        status = code;
    }

    private long elapsed() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    Fault unavailable(ConnectionMode mode, Reason reason) {
        int code = status;
        LOG.warn(
                "http_tool_unavailable run={} call={} mode={} reason={} status={} headersMs={}"
                    + " elapsedMs={}",
                run,
                call,
                mode,
                reason,
                code,
                code == 0 ? -1 : headersMs,
                elapsed());
        return new Fault(502, "HTTP_UNAVAILABLE", "业务查询服务暂不可用");
    }

    static Reason classify(Throwable failure) {
        Reason reason = Reason.OTHER;
        for (int i = 0; failure != null && i < 12; i++, failure = failure.getCause()) {
            if (failure instanceof HttpConnectTimeoutException) return Reason.CONNECT_TIMEOUT;
            if (failure instanceof HttpTimeoutException || failure instanceof TimeoutException)
                return Reason.DEADLINE;
            if (failure instanceof InterruptedException) return Reason.INTERRUPTED;
            if (failure instanceof CancellationException) return Reason.CANCELLED;
            if (failure instanceof SSLException) return Reason.TLS;
            if (failure instanceof ConnectException) return Reason.CONNECT;
            if (failure instanceof EOFException) return Reason.EOF;
            if (failure instanceof SocketException) return Reason.SOCKET;
            if (failure instanceof IOException) reason = Reason.IO;
        }
        return reason;
    }
}
