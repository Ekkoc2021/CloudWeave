package io.cloudweave.tool;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.identity.Actor;
import io.cloudweave.skill.SkillLibrary;
import org.springframework.stereotype.Component;

@Component
record RuntimeSkills(SkillLibrary skills) implements SkillValidation {
    @Override
    public void verify(Actor actor, String key, AgentSpec spec) {
        if (spec.discovery() != null) skills.router().validate(actor, spec.discovery());
        if (spec.routed() || spec.skillRef() != null || !spec.skill().isBlank())
            skills.resolve(actor, key, spec);
    }
}
