package io.cloudweave.cluster;

import java.lang.reflect.Method;

/** Installed only by a partitioned application, before timer registration. */
public interface BusinessScope {
    boolean schedules(Method job);
}
