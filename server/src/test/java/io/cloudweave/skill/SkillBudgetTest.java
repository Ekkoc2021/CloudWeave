package io.cloudweave.skill;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.common.Fault;
import io.cloudweave.governance.InferenceMeter;

import org.junit.jupiter.api.Test;

class SkillBudgetTest {
    @Test
    void neverTruncateInstructionsToMeetTheBudget() {
        var body = "Only use the assigned ticket. 禁止转授。";
        int n = InferenceMeter.count(body);
        assertThatNoException().isThrownBy(() -> SkillLibrary.checkBody(body, n));
        assertThatThrownBy(() -> SkillLibrary.checkBody(body, n - 1)).isInstanceOf(Fault.class);
    }
}
