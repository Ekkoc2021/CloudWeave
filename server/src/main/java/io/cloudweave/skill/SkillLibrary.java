package io.cloudweave.skill;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.common.Fault;
import io.cloudweave.governance.InferenceMeter;
import io.cloudweave.identity.Actor;
import io.cloudweave.production.LaunchRules;
import io.cloudweave.registry.Registry;
import io.cloudweave.runtime.Execution;

import org.springframework.stereotype.Service;

import java.util.*;

@Service
public record SkillLibrary(Registry registry, LaunchRules launch, SemanticRouter router) {
    public SkillProfile resolve(Actor a, String key, AgentSpec spec) {
        if (spec.routed()) return merge(a, key, spec, null, null);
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
     * A null selection checks the largest possible selection before publication. Conditions only
     * narrow the tools available through the release.
     */
    public record Selection(SkillProfile profile, List<String> refs) {}

    public Selection select(Execution e) {
        var key = e.task.run().agentKey();
        if (!e.spec.routed()) return new Selection(resolve(e.actor, key, e.spec), List.of());
        var profiles = new LinkedHashMap<String, SkillProfile>();
        var candidates = new ArrayList<SemanticRouter.Candidate>();
        var selected = new LinkedHashSet<String>();
        String message = e.task.input().message();
        for (var r : e.spec.studio().skills()) {
            var profile =
                    registry.resolve(e.actor, Registry.Kind.SKILL, r.ref(), SkillProfile.class);
            if (!profile.agents().isEmpty() && !profile.agents().contains(key))
                throw Fault.forbidden();
            profiles.put(r.ref(), profile);
            if (r.any().isEmpty()) selected.add(r.ref());
            else
                candidates.add(
                        new SemanticRouter.Candidate(
                                r.ref(),
                                profile.name()
                                        + " "
                                        + profile.summary()
                                        + " "
                                        + String.join(" ", r.any()),
                                r.matches(message)));
        }
        selected.addAll(router.select(e, true, message, candidates));
        return new Selection(
                merge(e.actor, key, e.spec, selected, profiles), List.copyOf(selected));
    }

    private SkillProfile merge(
            Actor a,
            String key,
            AgentSpec spec,
            Set<String> selected,
            Map<String, SkillProfile> profiles) {
        if (!spec.routed()) return resolve(a, key, spec);
        var cap = launch.current(a.project()).config().skills();
        var studio = spec.studio();
        var tools = new java.util.LinkedHashSet<String>();
        var always = new java.util.HashSet<String>();
        var body = new java.util.StringJoiner("\n");
        var summary = new java.util.StringJoiner("\n");
        boolean deferred = false, search = false;
        for (var r : studio.skills()) {
            var profile =
                    profiles == null
                            ? registry.resolve(a, Registry.Kind.SKILL, r.ref(), SkillProfile.class)
                            : profiles.get(r.ref());
            if (!profile.agents().isEmpty() && !profile.agents().contains(key))
                throw Fault.forbidden();
            if (!spec.tools().containsAll(profile.tools())) throw Fault.invalid("技能工具须在应用清单内");
            if (r.any().isEmpty()) always.addAll(profile.tools());
            if (selected != null && !selected.contains(r.ref())) continue;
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
