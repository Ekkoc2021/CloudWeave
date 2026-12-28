package io.cloudweave.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class RunPurposeTest {
    @Test
    void ordinaryKeysAndWorkflowCallsKeepTheirExecutionPath() {
        assertEquals(Run.Purpose.NORMAL, Run.Purpose.resolve("ev-ordinary-12345"));
        assertEquals(Run.Purpose.NORMAL, Run.Purpose.resolve("ej_regular"));
        assertEquals(Run.Purpose.NORMAL, Run.Purpose.resolve("wf:task:step:0"));
        assertEquals(Run.Purpose.NORMAL, Run.Purpose.resolve("delegate:task"));
    }

    @Test
    void skillVerificationDoesNotUseTheEvaluationGrader() {
        assertEquals(Run.Purpose.SKILL_ASSESSMENT, Run.Purpose.resolve("qa:run-id"));
        assertEquals(Run.Purpose.EVALUATION, Run.Purpose.resolve("ev:batch:1"));
        assertEquals(Run.Purpose.JUDGE, Run.Purpose.resolve("ej:batch:1"));
    }
}
