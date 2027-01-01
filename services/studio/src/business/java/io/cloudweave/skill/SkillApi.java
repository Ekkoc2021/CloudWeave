package io.cloudweave.skill;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.registry.Registry;
import io.cloudweave.catalog.ToolInputContract;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/admin/skills")
record SkillApi(Registry registry, ToolInputContract tools, Identities identities) {
    record Retire(@Positive long expectedRevision) {}

    record Package(@NotBlank String format, @NotNull @Valid SkillProfile config) {}

    @GetMapping
    List<Registry.Item<SkillProfile>> list(@Caller Actor a) {
        return registry.list(a, Registry.Kind.SKILL, SkillProfile.class);
    }

    private void validate(Actor a, SkillProfile config) {
        a.manage();
        config.check();
        if (!tools.allowed(a).containsAll(config.tools())) throw Fault.invalid("技能仅可引用当前项目已开放的工具");
    }

    @PutMapping("/{key}")
    Registry.Item<SkillProfile> publish(
            @Caller Actor a,
            @PathVariable String key,
            @Valid @RequestBody Registry.Change<SkillProfile> change) {
        validate(a, change.config());
        if (!change.enabled()) throw Fault.invalid("请使用注销接口");
        identities.fresh(a);
        return registry.save(a, Registry.Kind.SKILL, key, change, SkillProfile.class);
    }

    @PostMapping("/{key}/retire")
    Registry.Item<SkillProfile> retire(
            @Caller Actor a, @PathVariable String key, @Valid @RequestBody Retire body) {
        a.manage();
        identities.fresh(a);
        var config =
                registry.resolve(
                        a,
                        Registry.Kind.SKILL,
                        Json.key(key) + "@" + body.expectedRevision(),
                        SkillProfile.class);
        return registry.save(
                a,
                Registry.Kind.SKILL,
                key,
                new Registry.Change<>(body.expectedRevision(), false, config),
                SkillProfile.class);
    }

    @GetMapping("/{ref}/export")
    Package export(@Caller Actor a, @PathVariable String ref) {
        a.manage();
        return new Package(
                "cloudweave-skill-v1",
                registry.resolve(a, Registry.Kind.SKILL, ref, SkillProfile.class));
    }

    @PostMapping("/import")
    SkillProfile preview(@Caller Actor a, @Valid @RequestBody Package data) {
        a.manage();
        if (!"cloudweave-skill-v1".equals(data.format())) throw Fault.invalid("技能包格式不支持");
        validate(a, data.config());
        return data.config();
    }
}
