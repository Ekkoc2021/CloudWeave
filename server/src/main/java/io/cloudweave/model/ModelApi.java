package io.cloudweave.model;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.registry.Registry;

import jakarta.validation.Valid;

import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.concurrent.TimeUnit;

@RestController
@RequestMapping("/admin/models")
class ModelApi {
    private final ModelDirectory directory;
    private final Registry registry;
    private final Audit audit;

    ModelApi(ModelDirectory directory, Registry registry, Audit audit) {
        this.directory = directory;
        this.registry = registry;
        this.audit = audit;
    }

    @GetMapping("/providers")
    List<ModelDirectory.Provider> providers(@Caller Actor actor) {
        return directory.visible(actor);
    }

    @GetMapping
    List<Registry.Item<ModelProfile>> list(@Caller Actor actor) {
        return registry.list(actor, Registry.Kind.MODEL, ModelProfile.class);
    }

    @PutMapping("/{key}")
    Registry.Item<ModelProfile> save(
            @Caller Actor actor,
            @PathVariable String key,
            @RequestBody @Valid Registry.Change<ModelProfile> change) {
        actor.manage();
        if (change.enabled()) directory.validate(actor, change.config());
        else change.config().check();
        return registry.save(actor, Registry.Kind.MODEL, key, change, ModelProfile.class);
    }

    record Probe(String status, long elapsedMs, String capability) {}

    @PostMapping("/{ref}/probe")
    Probe probe(@Caller Actor actor, @PathVariable String ref) {
        actor.manage();
        var profile = registry.resolve(actor, Registry.Kind.MODEL, ref, ModelProfile.class);
        var client = directory.target(actor, ref, profile.kind()).client();
        audit.record(actor, "model.probe", ref);
        long start = System.nanoTime();
        try {
            boolean embedding = profile.kind() == ModelProfile.Kind.EMBEDDING;
            if (embedding) client.embed("CloudWeave test");
            else client.stream(List.of(new UserMessage("Reply with OK.")), ignored -> {});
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
