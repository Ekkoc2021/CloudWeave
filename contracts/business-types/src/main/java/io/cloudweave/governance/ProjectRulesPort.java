package io.cloudweave.governance;

import java.util.*;
import java.time.*;
import io.cloudweave.identity.Actor;

public interface ProjectRulesPort {
    record Version(long revision, Quota config) {}

    Version current(String project);
    Version update(Actor a, io.cloudweave.registry.RegistryPort.Change<Quota> change);
    long lock(String project);
    long billingLock(String project);
}
