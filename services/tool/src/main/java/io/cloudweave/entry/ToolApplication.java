package io.cloudweave.entry;

import io.cloudweave.transport.DomainApplication;

public final class ToolApplication {
    public static void main(String[] args) {
        DomainApplication.start("tool", args);
    }
}
