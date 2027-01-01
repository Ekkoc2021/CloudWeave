package io.cloudweave.production;

import java.util.*;
import java.time.*;
import io.cloudweave.identity.Actor;

public interface GuardPort {
    record Version(long revision, GuardPolicy config, boolean boxRegistered) {}

    Version current(String project);
    void check(Actor a, String text, Map<String, String> fields);
}
