package io.cloudweave.evaluation;

import com.fasterxml.jackson.databind.JsonNode;

/** Validated preparation, one isolated metered decision, deterministic interpretation. */
interface ProbeDefinition<I extends Record> {
    String kind();

    String title();

    String hint();

    Class<I> inputType();

    Object example();

    String system();

    // Return only the data allowed to reach the independent judge. Reject empty selections.
    Object prepare(I input, EvaluationContext context);

    Assessment interpret(I input, EvaluationContext context, JsonNode reply);
}
