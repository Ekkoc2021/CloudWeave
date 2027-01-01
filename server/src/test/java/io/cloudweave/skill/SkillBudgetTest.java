package io.cloudweave.skill;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.common.Fault;

import org.junit.jupiter.api.Test;

class SkillBudgetTest {
    @Test
    void neverTruncateInstructionsToMeetTheBudget() {
        var body = "Only use the assigned ticket. 禁止转授。";
        int n = io.cloudweave.model.TokenCount.count(body);
        assertThatNoException().isThrownBy(() -> SkillLibrary.checkBody(body, n));
        assertThatThrownBy(() -> SkillLibrary.checkBody(body, n - 1)).isInstanceOf(Fault.class);
    }
}
