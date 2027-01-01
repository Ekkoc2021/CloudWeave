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
        Compaction compaction,
        Experience experience,
        SkillFeedback feedback,
        CandidateQuery query,
        Identities identities) {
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
    Compaction.Result preview(@Caller Actor a, @Valid @RequestBody Preview preview) {
        a.manage();
        identities.fresh(a);
        return compaction.preview(preview.instructions());
    }
}
