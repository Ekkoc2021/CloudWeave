package io.cloudweave.model;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.registry.RegistryPort;

import jakarta.validation.Valid;

import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.concurrent.TimeUnit;

@RestController
@RequestMapping("/admin/models")
class ModelApi {
    private final ModelDirectory directory;
    private final RegistryPort registry;
    private final Audit audit;
    private final MeasuredCall meter;

    ModelApi(
            ModelDirectory directory,
            RegistryPort registry,
            Audit audit,
            io.cloudweave.governance.BillingPort ledger) {
        this.meter = new MeasuredCall(ledger);
        this.directory = directory;
        this.registry = registry;
        this.audit = audit;
    }

    @GetMapping("/providers")
    List<ModelDirectory.Provider> providers(@Caller Actor actor) {
        return directory.visible(actor);
    }

    @GetMapping
    List<RegistryPort.Item<ModelProfile>> list(@Caller Actor actor) {
        return registry.list(actor, RegistryPort.Kind.MODEL, ModelProfile.class);
    }

    @PutMapping("/{key}")
    RegistryPort.Item<ModelProfile> save(
            @Caller Actor actor,
            @PathVariable String key,
            @RequestBody @Valid RegistryPort.Change<ModelProfile> change) {
        actor.manage();
        if (change.enabled()) directory.validate(actor, change.config());
        else change.config().check();
        return registry.save(actor, RegistryPort.Kind.MODEL, key, change, ModelProfile.class);
    }

    record Probe(String status, long elapsedMs, String capability) {}

    @PostMapping("/{ref}/probe")
    Probe probe(@Caller Actor actor, @PathVariable String ref) {
        actor.manage();
        var profile = registry.resolve(actor, RegistryPort.Kind.MODEL, ref, ModelProfile.class);
        var client = directory.target(actor, ref, profile.kind()).client();
        audit.record(actor, "model.probe", ref);
        long start = System.nanoTime();
        try {
            boolean embedding = profile.kind() == ModelProfile.Kind.EMBEDDING;
            var target = directory.target(actor, ref, profile.kind());
            if (embedding) meter.embed(actor, null, "PROBE", target, "CloudWeave test");
            else {
                var prompt =
                        List.<org.springframework.ai.chat.messages.Message>of(
                                new UserMessage("Reply with OK."));
                meter.call(
                        meter.book(
                                actor,
                                null,
                                "PROBE",
                                profile,
                                TokenCount.estimate(prompt, List.of()),
                                null),
                        client,
                        c -> c.stream(prompt, ignored -> {}));
            }
            return new Probe(
                    "OK",
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start),
                    embedding ? "EMBEDDING_1024" : "CHAT");
        } catch (Fault known) {
            throw known;
        } catch (RuntimeException failure) {
            throw new Fault(502, "PROBE_FAILED", "探测失败，请核对模型名称、凭证和网络");
        }
    }
}
