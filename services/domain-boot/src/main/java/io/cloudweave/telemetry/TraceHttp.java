package io.cloudweave.telemetry;

import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.context.request.async.CallableProcessingInterceptor;
import org.springframework.web.context.request.async.WebAsyncUtils;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;

/** Install a context before bearer authentication. Never interpolate the actual URL or query. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
final class TraceHttp extends OncePerRequestFilter {
    private static final Pattern VARIABLE = Pattern.compile("\\{[^/}]+}");
    private static final Pattern LOCATION = Pattern.compile("/v1/runs/([0-9a-f-]{36})(?:/result)?");
    private final Map<String, String> templates = new HashMap<>();
    private final DomainTelemetry telemetry;

    TraceHttp(DomainTelemetry telemetry) throws IOException {
        this.telemetry = telemetry;
        new ClassPathResource("ownership.tsv").getContentAsString(StandardCharsets.UTF_8).lines()
                .map(line -> line.split("\\t", 2)[0])
                .filter(line -> line.matches("(GET|POST|PUT|PATCH|DELETE) /[a-zA-Z0-9/_.{}-]+"))
                .forEach(template -> templates.put(key(template), template));
    }

    private static String key(String route) {
        return VARIABLE.matcher(route).replaceAll("{}");
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return request.getRequestURI().startsWith("/actuator/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        try (var span = telemetry.http(req.getHeader("traceparent"), req.getHeader("X-Request-ID"))) {
            res.setHeader("X-Trace-ID", span.traceId());
            res.setHeader("traceparent", span.header());
            WebAsyncUtils.getAsyncManager(req).registerCallableInterceptor(TraceHttp.class, async(span.context()));
            boolean failed = true;
            try {
                chain.doFilter(req, res);
                failed = false;
            } finally {
                Object pattern = req.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
                if (pattern != null) {
                    String method = req.getMethod().equals("HEAD") ? "GET" : req.getMethod();
                    span.route(templates.getOrDefault(key(method + " " + pattern), "unmapped"));
                }
                linkRun(res, span);
                if (failed) span.finish(500);
                else if (req.isAsyncStarted()) listen(req, res, span);
                else span.finish(res.getStatus());
            }
        }
    }

    private void linkRun(HttpServletResponse response, DomainTelemetry.Span span) {
        var location = response.getHeader("Location");
        if (location == null) return;
        var match = LOCATION.matcher(location);
        if (match.matches()) {
            try {
                span.link(UUID.fromString(match.group(1)));
            } catch (IllegalArgumentException ignored) {
                // A malformed Location must not affect the response.
            }
        }
    }

    private void listen(HttpServletRequest request, HttpServletResponse response, DomainTelemetry.Span span) {
        try {
            request.getAsyncContext().addListener(new AsyncListener() {
                @Override public void onComplete(AsyncEvent e) { span.finish(response.getStatus()); }
                @Override public void onTimeout(AsyncEvent e) { span.finish(504); }
                @Override public void onError(AsyncEvent e) { span.finish(500); }
                @Override public void onStartAsync(AsyncEvent e) { e.getAsyncContext().addListener(this); }
            });
        } catch (IllegalStateException completed) {
            // Fast response completed before the listener was installed.
            span.finish(response.getStatus());
        }
    }

    static CallableProcessingInterceptor async(TraceContext trace) {
        return new CallableProcessingInterceptor() {
            private TraceContext.Scope active;
            @Override public <T> void preProcess(NativeWebRequest request, Callable<T> task) {
                active = trace.activate();
            }
            @Override public <T> void postProcess(NativeWebRequest req, Callable<T> task, Object result) {
                if (active != null) active.close();
            }
        };
    }
}
