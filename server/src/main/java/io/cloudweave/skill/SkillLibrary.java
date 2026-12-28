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
        if (spec.routed()) return select(a, key, spec, null);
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

    /**
     * A null query checks the largest possible selection before publication. Conditions only narrow
     * the tools available through the release.
     */
    public SkillProfile select(Actor a, String key, AgentSpec spec, String message) {
        if (!spec.routed()) return resolve(a, key, spec);
        var cap = launch.current(a.project()).config().skills();
        var studio = spec.studio();
        var tools = new java.util.LinkedHashSet<String>();
        var always = new java.util.HashSet<String>();
        var body = new java.util.StringJoiner("\n");
        var summary = new java.util.StringJoiner("\n");
        boolean deferred = false, search = false;
        for (var r : studio.skills()) {
            var profile = registry.resolve(a, Registry.Kind.SKILL, r.ref(), SkillProfile.class);
            if (!profile.agents().isEmpty() && !profile.agents().contains(key))
                throw Fault.forbidden();
            if (!spec.tools().containsAll(profile.tools())) throw Fault.invalid("技能工具须在应用清单内");
            if (r.any().isEmpty()) always.addAll(profile.tools());
            if (message != null && !r.matches(message)) continue;
            int single =
                    studio.perSkillTokens() == null
                            ? cap.contentLayerTokens()
                            : Math.min(studio.perSkillTokens(), cap.contentLayerTokens());
            checkBody(profile.instructions(), single);
            tools.addAll(profile.tools());
            summary.add(profile.name() + "：" + profile.summary());
            body.add("【" + profile.name() + "】" + profile.instructions());
            deferred |= profile.loading() == SkillProfile.Loading.ON_DEMAND;
            search |= profile.search();
        }
        if (!always.containsAll(spec.requiredTools())) throw Fault.invalid("常驻技能未覆盖必调工具");
        if (InferenceMeter.count(summary.toString()) > cap.nameLayerTokens())
            throw new Fault(422, "SKILL_NAME_LIMIT", "所选技能摘要总量超过项目预算");
        checkBody(
                body.toString(),
                studio.totalSkillTokens() == null
                        ? cap.contentLayerTokens()
                        : Math.min(studio.totalSkillTokens(), cap.contentLayerTokens()));
        // Empty selection deliberately has an empty visibility list. Never fall back to all tools.
        var merged =
                new SkillProfile(
                        "组合技能",
                        summary.toString(),
                        body.toString(),
                        deferred ? SkillProfile.Loading.ON_DEMAND : SkillProfile.Loading.INLINE,
                        search,
                        java.util.List.of(key),
                        java.util.List.copyOf(tools));
        merged.validate(key, spec);
        return merged;
    }

    static void checkBody(String body, int cap) {
        if (InferenceMeter.count(body) > cap)
            throw new Fault(422, "SKILL_CONTENT_LIMIT", "技能正文超过项目 Token 上限");
    }
}
