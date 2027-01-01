package io.cloudweave.production;

import java.util.*;
import java.time.*;
import io.cloudweave.identity.Actor;

public interface LaunchRulesPort {
    record Version(long revision, LaunchPolicy config) {}

    Version current(String project);
}
