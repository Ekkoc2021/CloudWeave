package io.cloudweave.entry;

import io.cloudweave.transport.DomainApplication;

public final class IamApplication {
    public static void main(String[] args) {
        DomainApplication.start("iam", args);
    }
}
