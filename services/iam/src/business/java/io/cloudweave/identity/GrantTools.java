package io.cloudweave.identity;

import java.util.Set;

/** The IAM grant editor only needs the names. Tool endpoints and credentials stay in Tool. */
interface GrantTools {
    Set<String> ISOLATED = io.cloudweave.production.GuardPolicy.BOX_NAMES;
    Set<String> allowed(Actor actor);
}
