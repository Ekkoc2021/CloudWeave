package io.cloudweave.evaluation;

/** Registered by trusted Spring components. Input may configure rules, never class names. */
interface EvaluationModule<I extends Record> {
    String kind();

    int phase();

    String title();

    String hint();

    Class<I> inputType();

    Object example();

    Assessment assess(I input, EvaluationContext context);
}
