package io.cloudweave.skill;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.common.Fault;
import io.cloudweave.governance.InferenceMeter;
import io.cloudweave.identity.Actor;
import io.cloudweave.production.LaunchRules;
import io.cloudweave.registry.Registry;

import org.springframework.stereotype.Service;

@Service
public record SkillLibrary(Registry registry, LaunchRules launch) {
    public SkillProfile resolve(Actor a, String key, AgentSpec spec) {
        if (spec.skillRef() == null && spec.skill().isBlank()) return null;
        var limits = launch.current(a.project()).config().skills();
        if (spec.skillRef() == null) {
            checkBody(spec.skill(), limits.contentLayerTokens());
            return null;
        }
        var profile = registry.resolve(a, Registry.Kind.SKILL, spec.skillRef(), SkillProfile.class);
        if (InferenceMeter.count(profile.name() + "\n" + profile.summary())
                > limits.nameLayerTokens())
            throw new Fault(422, "SKILL_NAME_LIMIT", "技能名称和摘要超过项目 Token 上限");
        checkBody(profile.instructions(), limits.contentLayerTokens());
        profile.validate(key, spec);
        return profile;
    }

    static void checkBody(String body, int cap) {
        if (InferenceMeter.count(body) > cap)
            throw new Fault(422, "SKILL_CONTENT_LIMIT", "技能正文超过项目 Token 上限");
    }
}
