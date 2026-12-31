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
    private final RunOutput output;
    private final io.cloudweave.common.Json json;
    private final Worker worker;
    private final Gateway gateway;
    private final int progressPollMs;
    private final int inlineLimit;
    private final RunSignals signals;
    private final io.cloudweave.cluster.ClusterRedis edge;

    private final io.cloudweave.governance.Admission admission;

    RunApi(
            RunStore store,
            RunOutput output,
            io.cloudweave.common.Json json,
            Worker worker,
            io.cloudweave.governance.Admission admission,
            Gateway gateway,
            RunSignals signals,
            io.cloudweave.cluster.ClusterRedis edge,
            @org.springframework.beans.factory.annotation.Value("${cw.events.progress-ms:240}")
                    int progressPollMs,
            @org.springframework.beans.factory.annotation.Value("${cw.events.inline-limit:16}")
                    int inlineLimit) {
        if (inlineLimit < 0 || inlineLimit > 32)
            throw new IllegalArgumentException("cw.events.inline-limit 应在 0–32 之间");
        this.inlineLimit = inlineLimit;
        this.edge = edge;
        if (progressPollMs < 80 || progressPollMs > 240)
            throw new IllegalArgumentException("cw.events.progress-ms 必须为 80–240 毫秒");
        this.progressPollMs = progressPollMs;
        this.signals = signals;
        this.gateway = gateway;
        this.admission = admission;
        this.store = store;
        this.output = output;
        this.json = json;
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
        edge.enter(a.project());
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

    @PostMapping("/v1/agents/{key}/invoke")
    ResponseEntity<StreamingResponseBody> invoke(
            @Caller Actor actor,
            @PathVariable String key,
            @RequestHeader("Idempotency-Key") String idem,
            @RequestParam(required = false) Boolean stream,
            @Valid @RequestBody Run.Input input,
            HttpServletResponse response)
            throws IOException {
        edge.enter(actor.project());
        RunStore.Invocation submission;
        try {
            submission = store.invoke(actor, key, idem, input, stream);
        } catch (Fault f) {
            admission.denied(actor, "RUN", f);
            throw f;
        }
        var run = submission.run();
        var id = run.runId();
        if ("queued".equals(run.status())) worker.wake();
        response.setHeader("Location", "/v1/runs/" + id + "/result");
        response.setHeader("X-CW-Run-Id", id.toString());
        if (submission.stream()) return stream(actor, id, 0, response, true);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(
                        out -> {
                            try {
                                var result = await(actor, id);
                                if (!result.run().terminal()) response.setStatus(202);
                                out.write(json.write(result).getBytes(StandardCharsets.UTF_8));
                            } catch (Fault f) {
                                response.setStatus(f.status);
                                out.write(json.write(f.problem()).getBytes(StandardCharsets.UTF_8));
                            }
                        });
    }

    // Async servlet writer; no database connection is held while waiting for the worker.
    private RunOutput.Result await(Actor actor, UUID id) {
        var until = Instant.now().plusSeconds(105);
        try (var watch = signals.subscribe(id)) {
            while (!store.head(actor, id).terminal() && Instant.now().isBefore(until))
                watch.await(500);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new Fault(503, "WAIT_INTERRUPTED", "等待中断，请使用原幂等键查询");
        }
        return output.result(actor, id);
    }

    @GetMapping("/v1/runs/{id}/result")
    ResponseEntity<RunOutput.Result> result(@Caller Actor actor, @PathVariable UUID id) {
        var result = output.result(actor, id);
        return ResponseEntity.status(result.run().terminal() ? 200 : 202)
                .cacheControl(CacheControl.noStore())
                .body(result);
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
        return stream(a, id, after, response, false);
    }

    private ResponseEntity<StreamingResponseBody> stream(
            Actor a, UUID id, int after, HttpServletResponse response, boolean invoke)
            throws IOException {
        if (after < 0) throw Fault.invalid("无效的事件序号");
        var head = store.head(a, id);
        if (head.terminal() && head.lastSequence() <= after)
            return ResponseEntity.noContent().build();
        if (head.terminal() && head.lastSequence() - after <= inlineLimit) {
            var first = output.page(a, id, after, invoke);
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
                                    var current = output.page(a, id, cursor, invoke);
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
