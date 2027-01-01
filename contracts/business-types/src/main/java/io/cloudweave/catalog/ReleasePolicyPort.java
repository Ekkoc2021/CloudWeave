package io.cloudweave.catalog;

import java.util.*;
import java.time.*;
import io.cloudweave.identity.Actor;

public interface ReleasePolicyPort {
    record Evidence(UUID plan, UUID baseline, UUID candidate, UUID suite, UUID release) {
        public boolean complete() {
            return plan != null
                    && baseline != null
                    && candidate != null
                    && suite != null
                    && release != null;
        }
    }

    interface Regression {
        boolean prepare(Actor actor, String key, long revision, Long deploymentVersion);
        void verify(Actor actor, String key, UUID candidate);
    }

    interface Verifier {
        void check(Actor actor, String shadow, UUID candidate, Evidence evidence);
    }

    record CanaryLimits(int minimum, int maxError, int maxPercent) {
        public CanaryLimits {
            if (minimum < 1
                    || minimum > 10000
                    || maxError < 1
                    || maxError > 100
                    || maxPercent < 1
                    || maxPercent > 99) throw new IllegalArgumentException("强制灰度参数超出范围");
        }

        boolean permits(int samples, int error, int percent) {
            return samples >= minimum && error <= maxError && percent <= maxPercent;
        }
    }


}
