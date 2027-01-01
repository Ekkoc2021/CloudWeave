package io.cloudweave.model;

import java.util.*;
import java.time.*;
import io.cloudweave.identity.Actor;

public interface ModelDirectoryPort {
    record Target(ModelProfile profile, ModelPort client) {}

    Target target(Actor actor, String ref, ModelProfile.Kind kind);
}
