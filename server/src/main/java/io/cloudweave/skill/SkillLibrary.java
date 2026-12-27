package io.cloudweave.skill;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.identity.Actor;
import io.cloudweave.registry.Registry;

import org.springframework.stereotype.Service;

@Service
public record SkillLibrary(Registry registry) {
    public SkillProfile resolve(Actor a, String key, AgentSpec spec) {
        if (spec.skillRef() == null) return null;
        var profile = registry.resolve(a, Registry.Kind.SKILL, spec.skillRef(), SkillProfile.class);
        profile.validate(key, spec);
        return profile;
    }
}
