package io.cloudweave.runtime;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.*;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

@RestController
public class RunApi {
    private final RunStore store;
    private final Worker worker;
    private final Gateway gateway;
    private final int progressPollMs;
    private final int inlineLimit;
    private final RunSignals signals;

    private final io.cloudweave.governance.Admission admission;

    RunApi(
            RunStore store,
            Worker worker,
            io.cloudweave.governance.Admission admission,
            Gateway gateway,
            RunSignals signals,
            @org.springframework.beans.factory.annotation.Value("${cw.events.progress-ms:240}")
                    int progressPollMs,
            @org.springframework.beans.factory.annotation.Value("${cw.events.inline-limit:16}")
                    int inlineLimit) {
        if (inlineLimit < 0 || inlineLimit > 32)
            throw new IllegalArgumentException("cw.events.inline-limit 应在 0–32 之间");
        this.inlineLimit = inlineLimit;
        if (progressPollMs < 80 || progressPollMs > 240)
            throw new IllegalArgumentException("cw.events.progress-ms 必须为 80–240 毫秒");
        this.progressPollMs = progressPollMs;
        this.signals = signals;
        this.gateway = gateway;
        this.admission = admission;
        this.store = store;
        this.worker = worker;
    }

    @PostMapping("/v1/agents/{key}/runs")
    ResponseEntity<Run> create(
            @Caller Actor a,
            @PathVariable String key,
            @RequestHeader("Idempotency-Key") String idem,
            @Valid @RequestBody Run.Input input) {
        return submit(a, key, idem, input);
    }

    @PostMapping("/v1/gateway/runs")
    ResponseEntity<Run> route(
            @Caller Actor a,
            @RequestHeader("Idempotency-Key") String idem,
            @Valid @RequestBody Run.Input input) {
        return submit(a, null, idem, input);
    }

    private ResponseEntity<Run> submit(Actor a, String key, String idem, Run.Input input) {
        Run run;
        try {
            run = key == null ? gateway.create(a, idem, input) : store.create(a, key, idem, input);
        } catch (io.cloudweave.common.Fault f) {
            admission.denied(a, "RUN", f);
            throw f;
        }
        if ("queued".equals(run.status())) worker.wake();
        return ResponseEntity.accepted().location(URI.create("/v1/runs/" + run.runId())).body(run);
    }

    @GetMapping("/v1/runs/{id}")
    Run get(@Caller Actor a, @PathVariable UUID id) {
        return store.require(a, id);
    }

    @PostMapping("/v1/runs/{id}/cancel")
    Run cancel(@Caller Actor a, @PathVariable UUID id) {
        Run result = store.cancel(a, id);
        if ("cancelled".equals(result.status())) worker.interrupt(id);
        return result;
    }

    @GetMapping(value = "/v1/runs/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<StreamingResponseBody> stream(
            @Caller Actor a,
            @PathVariable UUID id,
            @RequestHeader(name = "Last-Event-ID", defaultValue = "0") int after,
            HttpServletResponse response)
            throws IOException {
        if (after < 0) throw Fault.invalid("无效的事件序号");
        if (inlineLimit == 0) {
            if (!store.hasStream(a, id, after)) return ResponseEntity.noContent().build();
        } else {
            var first = store.readPage(a, id, after, true, inlineLimit + 1);
            if (first.terminal()) {
                if (first.events().isEmpty()) return ResponseEntity.noContent().build();
                var bytes = EventFrames.inline(first, inlineLimit);
                if (bytes.isPresent()) {
                    response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
                    response.setHeader("Cache-Control", "no-store");
                    response.setHeader("X-Accel-Buffering", "no");
                    response.setHeader("X-CW-Replay", "inline");
                    response.setContentLength(bytes.get().length);
                    response.getOutputStream().write(bytes.get());
                    // The servlet response has been handled. Do not start an asynchronous task.
                    return null;
                }
            }
        }
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("X-Accel-Buffering", "no")
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(
                        out -> {
                            int cursor = after;
                            long ping = 0;
                            var until = Instant.now().plusSeconds(105);
                            try (var watch = signals.subscribe(id)) {
                                while (Instant.now().isBefore(until)) {
                                    var current = store.page(a, id, cursor);
                                    var events = current.events();
                                    for (var e : events) {
                                        out.write(EventFrames.encode(e));
                                        cursor = e.seq();
                                    }
                                    if (System.currentTimeMillis() >= ping) {
                                        out.write(
                                                ": keepalive\n\n".getBytes(StandardCharsets.UTF_8));
                                        ping = System.currentTimeMillis() + 10000;
                                    }
                                    out.flush();
                                    if (current.terminal() && events.size() < 100) return;
                                    if (events.size() < 100)
                                        watch.await(events.isEmpty() ? 240 : progressPollMs);
                                }
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            } catch (Fault revoked) { // Permissions changed while the response was
                                // open. End the stream without replay.
                            } catch (IOException ignored) {
                                // A subscriber may disappear while the independently persisted run
                                // continues.
                            }
                        });
    }
}
