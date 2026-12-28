package io.cloudweave.skill;

import io.cloudweave.catalog.*;
import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.registry.Registry;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
record ExperienceApi(
        Experience experience,
        Catalog catalog,
        SkillLibrary skills,
        Identities identities,
        io.cloudweave.governance.Admission admission,
        Audit audit) {
    record Decision(
            @NotNull UUID release,
            @NotBlank @Size(max = 512) String path,
            @NotNull Experience.Action action,
            String skillKey) {}

    record Warm(@NotNull UUID release) {}

    record Preview(@NotBlank @Size(max = 4000) String instructions) {}

    @GetMapping("/admin/agents/{key}/experience")
    List<Experience.Candidate> candidates(@Caller Actor a, @PathVariable String key) {
        return experience.list(a, key);
    }

    @PostMapping("/admin/agents/{key}/experience")
    Experience.Candidate decide(
            @Caller Actor a, @PathVariable String key, @Valid @RequestBody Decision decision) {
        return experience.decide(
                a,
                key,
                decision.release(),
                decision.path(),
                decision.action(),
                decision.skillKey());
    }

    @PostMapping("/admin/skills/compact")
    SkillCompactor.Result preview(@Caller Actor a, @Valid @RequestBody Preview preview) {
        a.manage();
        identities.fresh(a);
        return SkillCompactor.apply(preview.instructions());
    }

    @PostMapping("/admin/agents/{key}/warm")
    Map<String, Object> warm(
            @Caller Actor a, @PathVariable String key, @Valid @RequestBody Warm request) {
        a.manage();
        identities.fresh(a);
        var release = catalog.version(a, Json.key(key), null);
        if (!release.id().equals(request.release())) throw Fault.conflict("应用版本已变化");
        var spec = release.spec();
        var plan = spec.discovery();
        if (plan == null || plan.skills() == DiscoveryPlan.Match.KEYWORD)
            throw Fault.invalid("请先发布语义技能路由");
        var texts = new ArrayList<String>();
        for (var route : spec.studio().skills()) {
            if (route.any().isEmpty()) continue;
            var profile =
                    skills.registry()
                            .resolve(a, Registry.Kind.SKILL, route.ref(), SkillProfile.class);
            if (!profile.agents().isEmpty() && !profile.agents().contains(key))
                throw Fault.forbidden();
            texts.add(SkillLibrary.description(profile, route));
        }
        UUID slot = admission.search(a);
        try {
            var count = skills.router().warm(a, plan, texts);
            audit.record(a, "skill.warm", key + "/" + release.id());
            return Map.of("release", release.id(), "candidates", count);
        } finally {
            admission.release(slot);
        }
    }
}
