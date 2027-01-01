package io.cloudweave.knowledge;

/** Stable public fallback text shared by generation and replay grading. */
public final class RagAnswer {
    private RagAnswer() {}

    public static final String REFUSAL = "没有找到足够的授权资料，无法确认答案。";

    public static boolean refused(String answer) {
        return REFUSAL.equals(answer);
    }
}
