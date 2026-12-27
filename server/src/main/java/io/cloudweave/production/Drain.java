package io.cloudweave.production;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;

import jakarta.servlet.*;
import jakarta.servlet.http.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.availability.*;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** A per-process switch guarded by a deployment-selected operator project. Never a cluster flag. */
@RestController
public class Drain extends OncePerRequestFilter {
    public record View(UUID instance, boolean draining, int activeWorkers) {}

    public record Change(UUID instance, Boolean draining) {}

    private final UUID instance = UUID.randomUUID();
    private volatile boolean draining;
    private final AtomicInteger active = new AtomicInteger();
    private final String project;
    private final ApplicationEventPublisher events;
    private final Audit audit;
    private final Identities identities;

    public Drain(
            @Value("${cw.operator-project:}") String project,
            ApplicationEventPublisher events,
            Audit audit,
            Identities identities) {
        this.project = project;
        this.events = events;
        this.audit = audit;
        this.identities = identities;
    }

    public boolean accepting() {
        return !draining;
    }

    public synchronized boolean acquire() {
        if (draining) return false;
        active.incrementAndGet();
        return true;
    }

    public void release() {
        active.decrementAndGet();
    }

    private void authorize(Actor a) {
        a.own();
        if (project.isBlank() || !project.equals(a.project())) throw Fault.forbidden();
        identities.fresh(a);
    }

    @GetMapping("/admin/instance")
    public View view(@Caller Actor a) {
        authorize(a);
        return new View(instance, draining, active.get());
    }

    @PutMapping("/admin/instance")
    public synchronized View change(@Caller Actor a, @RequestBody Change c) {
        authorize(a);
        if (!instance.equals(c.instance()) || c.draining() == null)
            throw Fault.conflict("请直连同一副本并确认实例标识");
        audit.record(
                a, c.draining() ? "instance.draining" : "instance.serving", instance.toString());
        draining = c.draining();
        AvailabilityChangeEvent.publish(
                events,
                this,
                draining ? ReadinessState.REFUSING_TRAFFIC : ReadinessState.ACCEPTING_TRAFFIC);
        return new View(instance, draining, active.get());
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws IOException, ServletException {
        if (draining
                && req.getMethod().equals("POST")
                && req.getRequestURI()
                        .matches(
                                "/v1/(gateway/runs|(agents|workflows|knowledge-bases)/[^/]+/(runs|search))")) {
            res.setStatus(503);
            res.setHeader("Retry-After", "3");
            res.setContentType("application/json");
            res.getWriter().write("{\"code\":\"DRAINING\",\"retryable\":true}");
            return;
        }
        chain.doFilter(req, res);
    }
}
