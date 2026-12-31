package io.cloudweave.transport;

import io.cloudweave.identity.Actor;
import io.cloudweave.identity.Identities;

import java.time.Instant;

/** Only identifiers travel downstream. The callee rechecks the current grant. */
public record Subject(String project, String client, String user, Instant until) {
    public static Subject of(Actor actor) {
        return new Subject(actor.project(), actor.client(), actor.user(), actor.validUntil());
    }

    public Actor resolve(Identities identities) {
        return identities.resolve(project, client, user, until);
    }
}
