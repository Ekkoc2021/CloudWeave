package io.cloudweave.skill;

import io.cloudweave.catalog.*;
import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.registry.Registry;
import io.cloudweave.skill.SkillQuality.Example;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
record ExperienceApi(
        Experience experience,
        SkillFeedback feedback,
        CandidateQuery query,
        Catalog catalog,
        SkillLibrary skills,
        Identities identities,
        io.cloudweave.governance.Admission admission,
        Audit audit) {
    record Decision(
            @NotNull UUID release,
            @NotBlank @Size(max = 512) String path,
            @NotNull Experience.Action action,
            String skillKey,
            UUID exam) {}

    record Exam(
            @NotNull UUID release,
            @NotBlank @Size(max = 512) String path,
            UUID previous,
            @NotNull @Size(min = 4, max = 12) List<@NotNull @Valid Example> cases) {}

    record Report(@NotNull SkillFeedback.Reason reason) {}

    record Resolve(@NotNull SkillFeedback.Resolution resolution) {}

    @GetMapping("/admin/agents/{key}/experience/tests/{exam}")
    List<CandidateQuery.Detail> details(
            @Caller Actor a, @PathVariable String key, @PathVariable UUID exam) {
        return query.details(a, key, exam);
    }

    @PostMapping("/admin/agents/{key}/experience/tests")
    Experience.Candidate assess(
            @Caller Actor a, @PathVariable String key, @Valid @RequestBody Exam exam) {
        return experience.start(a, key, exam.release(), exam.path(), exam.cases(), exam.previous());
    }

    @PostMapping("/v1/runs/{id}/feedback")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    void report(@Caller Actor a, @PathVariable UUID id, @Valid @RequestBody Report report) {
        feedback.report(a, id, report.reason());
    }

    @GetMapping("/admin/agents/{key}/feedback")
    List<SkillFeedback.Issue> queue(@Caller Actor a, @PathVariable String key) {
        return feedback.queue(a, key);
    }

    @PostMapping("/admin/agents/{key}/feedback/{id}/resolve")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    void resolve(
            @Caller Actor a,
            @PathVariable String key,
            @PathVariable UUID id,
            @Valid @RequestBody Resolve request) {
        feedback.resolve(a, key, id, request.resolution());
    }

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
                decision.skillKey(),
                decision.exam());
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
