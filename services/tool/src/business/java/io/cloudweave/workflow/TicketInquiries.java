package io.cloudweave.workflow;

import io.cloudweave.common.Audit;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.*;
import io.cloudweave.resilience.CircuitBreaker;

import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.util.*;
import java.util.concurrent.Semaphore;

@Service
final class TicketInquiries {
    private final TicketInquirySettings settings;
    private final TicketInquiryPort port;
    private final Identities identities;
    private final CircuitBreaker breaker;
    private final Audit audit;
    private final Map<String, Semaphore> capacity = new HashMap<>();

    TicketInquiries(
            TicketInquirySettings settings,
            TicketGateway.Settings writes,
            TicketInquiryPort port,
            Identities identities,
            CircuitBreaker breaker,
            Audit audit) {
        this.settings = settings;
        this.port = port;
        this.identities = identities;
        this.breaker = breaker;
        this.audit = audit;
        for (var d : settings.destinations()) {
            // A read-only pilot cannot also be a write target of the built-in gateway.
            if (writes.destinations() != null
                    && writes.destinations().stream()
                            .anyMatch(
                                    w ->
                                            w.project().equals(d.project())
                                                    || sameEndpoint(w.url(), d.url())))
                throw new IllegalArgumentException("只读工单试点与写入目的地冲突");
            capacity.put(d.project(), new Semaphore(d.parallelism()));
        }
    }

    private static boolean sameEndpoint(URI left, URI right) {
        return left.getHost().equalsIgnoreCase(right.getHost()) && port(left) == port(right);
    }

    private static int port(URI uri) {
        return uri.getPort() >= 0 ? uri.getPort() : "https".equals(uri.getScheme()) ? 443 : 80;
    }

    boolean enabled(Actor actor) {
        actor.own();
        identities.fresh(actor);
        return settings.destination(actor.project()).isPresent();
    }

    TicketInquiryPort.Snapshot lookup(Actor actor, String ticket) {
        actor.own();
        identities.fresh(actor);
        var d =
                settings.destination(actor.project())
                        .filter(b -> b.tickets().contains(ticket))
                        .orElseThrow(Fault::missing);
        var slots = capacity.get(actor.project());
        if (!slots.tryAcquire()) throw new Fault(429, "INQUIRY_BUSY", "查证并发已满");
        try {
            var key =
                    new CircuitBreaker.Key(
                            d.project(), "ticket-inquiry", "readonly", d.protocol().name());
            var permit =
                    breaker.acquire(key)
                            .orElseThrow(() -> new Fault(503, "INQUIRY_OPEN", "查证暂不可用"));
            Optional<TicketInquiryPort.Snapshot> response;
            try {
                response = port.find(actor.project(), ticket);
                if (response.isPresent()) {
                    var snapshot = response.get();
                    if (!ticket.equals(snapshot.ticket())
                            || snapshot.version() < 1
                            || snapshot.state() == null) throw TicketInquiryPort.unavailable();
                }
            } catch (RuntimeException error) {
                breaker.finish(permit, true, d.threshold(), d.cooldownSeconds());
                audit.record(actor, "inquiry.unknown", ticket);
                throw TicketInquiryPort.unavailable();
            }
            breaker.finish(permit, false, d.threshold(), d.cooldownSeconds());
            identities.fresh(actor);
            audit.record(actor, response.isPresent() ? "inquiry.found" : "inquiry.absent", ticket);
            return response.orElseThrow(Fault::missing);
        } finally {
            slots.release();
        }
    }
}

@RestController
@RequestMapping("/admin/ticket-inquiries")
record TicketInquiryApi(TicketInquiries service) {
    record Availability(boolean enabled) {}

    @GetMapping
    Availability capability(@Caller Actor actor) {
        return new Availability(service.enabled(actor));
    }

    @GetMapping("/{ticket}")
    ResponseEntity<TicketInquiryPort.Snapshot> find(
            @Caller Actor actor, @PathVariable String ticket) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(service.lookup(actor, ticket));
    }
}
