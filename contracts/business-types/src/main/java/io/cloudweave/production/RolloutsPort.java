package io.cloudweave.production;

import java.util.*;
import java.time.*;
import io.cloudweave.identity.Actor;

public interface RolloutsPort {
    record Route(UUID trial, UUID release) {}

    record Stats(long ok, long failed, long running) {
        long total() {
            return ok + failed;
        }

        boolean trips(int minimum, int threshold) {
            return total() >= minimum && 100 * failed >= threshold * total();
        }
    }

    Route choose(Actor a, String key, UUID active);
}
