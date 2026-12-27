package io.cloudweave.identity;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class AccessTest {
    @Test
    void workerIdentityCannotBeAmbiguous() {
        var admin = new Access.Client("line", "web", "user", "a".repeat(32), true, null, null);
        var staff = new Access.Client("line", "web", "user", "b".repeat(32), false, null, null);
        assertThatThrownBy(() -> new Access(List.of(admin, staff)))
                .isInstanceOf(IllegalStateException.class);
    }
}
