package io.cloudweave.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.ContinuousEvaluation.*;

import org.junit.jupiter.api.Test;

import java.util.UUID;

class ContinuousEvaluationTest {
    @Test
    void conservativeSamplingIsEvenAndBounded() {
        for (int rate = 1; rate <= 100; rate++) {
            var spec = new Spec(UUID.randomUUID(), Risk.STANDARD, 300, 96, rate, 999);
            spec.validate(300);
            int n = 0;
            for (int i = 0; i < 96; i++) {
                if (spec.selects(i)) n++;
                assertEquals((int) Math.ceil((i + 1) * rate / 100d), n);
            }
        }
    }

    @Test
    void highRiskCannotBeThinned() {
        var id = UUID.randomUUID();
        assertThrows(Fault.class, () -> new Spec(id, Risk.HIGH, 300, 10, 99, 100).validate(300));
        assertThrows(Fault.class, () -> new Spec(id, Risk.HIGH, 299, 10, 100, 100).validate(300));
        assertThrows(Fault.class, () -> new Spec(id, Risk.HIGH, 300, 97, 100, 100).validate(300));
        assertThrows(Fault.class, () -> new Spec(id, Risk.HIGH, 300, 10, 100, 0).validate(300));
    }
}
