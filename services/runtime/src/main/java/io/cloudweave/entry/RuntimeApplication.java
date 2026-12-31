package io.cloudweave.entry;

import io.cloudweave.transport.DomainApplication;

public final class RuntimeApplication {
    public static void main(String[] args) {
        DomainApplication.start("runtime", args);
    }
}
