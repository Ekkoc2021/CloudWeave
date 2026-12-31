package io.cloudweave.cluster;

import java.lang.annotation.*;

/** Ownership of scheduled callbacks only. Other methods on the bean remain available. */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
@Inherited
public @interface RunsOn {
    NodeRoles.Role value();
}
