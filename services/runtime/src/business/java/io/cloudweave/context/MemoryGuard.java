package io.cloudweave.context;

public final class MemoryGuard {
    private MemoryGuard() {}

    public static boolean eligible(String text) {
        return io.cloudweave.common.UntrustedText.eligible(text);
    }
}
