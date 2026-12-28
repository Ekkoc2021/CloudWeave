package io.cloudweave.skill;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.catalog.StudioSpec.Learning;
import io.cloudweave.common.Fault;

import org.junit.jupiter.api.Test;

import java.util.*;

class SkillQualityTest {
    final Learning plan = new Learning(2, 3, null, null, null);

    private SkillQuality.Score score(String... choices) {
        return SkillQuality.grade(
                new Learning(2, 3, 4, 75, 2),
                "a,b",
                new Boolean[] {true, true, false, false},
                choices);
    }

    @Test
    void neverAcceptAnUnknownPathMissingEntryOrFalsePositive() {
        assertTrue(score("a,b", "", "", "").passed());
        assertFalse(score("a,b", "a,b", "", "a,b").passed());
        assertFalse(score("a,b", "a,b", "", "b,a").passed());
        assertFalse(score("a,b", "a,b", "").passed());
        assertFalse(score("a,b", "a,b", "", "", "").passed());
    }

    @Test
    void noImplicitBypassWhenOldReleaseIsLoaded() {
        assertEquals(90, plan.minPercent());
        assertEquals(4, plan.minCases());
        assertEquals(2, plan.reviewers());
        assertEquals("ab1", SkillQuality.canonical(" ＡB　１"));
        assertThrows(
                Fault.class,
                () ->
                        SkillQuality.validate(
                                Collections.nCopies(4, new SkillQuality.Example("题", true)), plan));
    }
}
