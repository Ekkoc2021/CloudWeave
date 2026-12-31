package io.cloudweave.model;

import io.cloudweave.common.Fault;
import io.cloudweave.resilience.ResiliencePolicy.Failure;

import org.springframework.http.*;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.client.ResponseErrorHandler;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;

import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.TimeoutException;

/** Keep status and backoff metadata, discard provider payloads and credential-bearing headers. */
final class ProviderErrors {
    private ProviderErrors() {}

    record Problem(Failure reason, long delayMs, Fault fault) {}

    /** A model service reports only the classified failure, never the raw provider exception. */
    static final class Remote extends RuntimeException {
        final Problem problem;

        Remote(Problem problem) {
            super(problem.fault().code);
            this.problem = problem;
        }
    }

    private static final class Status extends RuntimeException {
        final int code;
        final long retryAfter;

        Status(int code, String header) {
            this.code = code;
            retryAfter = parseDelay(header);
        }
    }

    static long parseDelay(String value) {
        if (value == null) return 0;
        try {
            if (value.matches("[0-9]+")) return Math.multiplyExact(Long.parseLong(value), 1000);
            var date = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME);
            return Math.max(0, Duration.between(Instant.now(), date.toInstant()).toMillis());
        } catch (ArithmeticException | NumberFormatException ex) {
            return Long.MAX_VALUE;
        } catch (DateTimeException ex) {
            return 0;
        }
    }

    static ResponseErrorHandler handler() {
        return new ResponseErrorHandler() {
            public boolean hasError(ClientHttpResponse r) throws IOException {
                return !r.getStatusCode().is2xxSuccessful();
            }

            public void handleError(URI uri, HttpMethod method, ClientHttpResponse r)
                    throws IOException {
                throw new Status(
                        r.getStatusCode().value(),
                        r.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
            }
        };
    }

    static ExchangeFilterFunction filter() {
        return (req, next) ->
                next.exchange(req)
                        .flatMap(
                                r -> {
                                    if (r.statusCode().is2xxSuccessful()) return Mono.just(r);
                                    var failure =
                                            new Status(
                                                    r.statusCode().value(),
                                                    r.headers()
                                                            .asHttpHeaders()
                                                            .getFirst(HttpHeaders.RETRY_AFTER));
                                    return r.releaseBody().then(Mono.error(failure));
                                });
    }

    private static Problem temporary(Failure f, long delay) {
        return new Problem(f, delay, new Fault(503, "MODEL_" + f, "模型服务暂不可用"));
    }

    static Problem classify(Throwable error) {
        for (var cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof Remote remote) return remote.problem;
            if (cause instanceof Fault fault)
                return new Problem(
                        ("EMPTY_RESPONSE".equals(fault.code) || "LOW_OUTPUT".equals(fault.code))
                                ? Failure.EMPTY
                                : null,
                        0,
                        fault);
            if (cause instanceof Status s) {
                if (s.code == 429) return temporary(Failure.RATE_LIMIT, s.retryAfter);
                if (s.code == 408 || s.code == 504) return temporary(Failure.TIMEOUT, s.retryAfter);
                if (s.code >= 500) return temporary(Failure.SERVER, s.retryAfter);
                String code = s.code == 401 || s.code == 403 ? "MODEL_AUTH" : "MODEL_REQUEST";
                return new Problem(null, 0, new Fault(502, code, "模型拒绝请求，请核对服务授权和参数"));
            }
            if (cause instanceof SocketTimeoutException
                    || cause instanceof TimeoutException
                    || cause instanceof java.net.http.HttpTimeoutException)
                return temporary(Failure.TIMEOUT, 0);
            // Only classify an EOF on the HTTP request path as a connection loss.
            // A truncated response decoded after headers may be a protocol violation.
            if (cause
                            instanceof
                            org.springframework.web.reactive.function.client
                                            .WebClientRequestException
                                    request
                    && request.getCause() instanceof java.io.EOFException)
                return temporary(Failure.CONNECTION, 0);
            if (cause instanceof ConnectException
                    || cause instanceof SocketException
                    || cause instanceof UnknownHostException)
                return temporary(Failure.CONNECTION, 0);
        }
        return new Problem(null, 0, new Fault(502, "MODEL_PROTOCOL", "模型响应无法处理"));
    }
}
