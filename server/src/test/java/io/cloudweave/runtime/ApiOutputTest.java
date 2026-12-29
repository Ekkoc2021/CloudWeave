package io.cloudweave.runtime;

import static io.cloudweave.catalog.ApiOutput.Delivery.*;
import static io.cloudweave.catalog.ApiOutput.Mode.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.cloudweave.catalog.ApiOutput;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.MemberProfile.Channel;
import io.cloudweave.identity.MemberProfile.Role;
import io.cloudweave.identity.Rights;

import org.junit.jupiter.api.Test;

import java.util.*;

class ApiOutputTest {
    private Actor caller(String member, Channel channel) {
        return new Actor(
                "line-a",
                "client",
                member,
                false,
                Set.of("assistant"),
                Set.of(),
                Role.VIEWER,
                channel,
                false,
                1,
                null,
                new Rights(Set.of("assistant"), Set.of(), Set.of()));
    }

    @Test
    void onlyExplicitDirectMemberReceivesReasoning() {
        var output = new ApiOutput(AUTO, STREAM, FINAL, STREAM, Set.of("desk"));
        assertThat(output.forCaller(caller("desk", Channel.KEY)).reasoning()).isEqualTo(STREAM);
        assertThat(output.forCaller(caller("desk", Channel.ENTERPRISE)).reasoning())
                .isEqualTo(STREAM);
        assertThat(output.forCaller(caller("desk", Channel.DELEGATED)).reasoning()).isEqualTo(OFF);
        assertThat(output.forCaller(caller("desk", Channel.BOOTSTRAP)).reasoning()).isEqualTo(OFF);
        assertThat(output.forCaller(caller("desk2", Channel.KEY)).reasoning()).isEqualTo(OFF);
        assertThat(ApiOutput.DEFAULT.forCaller(caller("desk", Channel.KEY)).reasoning())
                .isEqualTo(OFF);
    }

    @Test
    void modeControlsTransportAndJsonNeverReleasesDeltas() {
        var actor = caller("desk", Channel.KEY);
        var output = new ApiOutput(JSON, STREAM, STREAM, STREAM, Set.of("desk")).forCaller(actor);
        assertThat(output.negotiate(null)).isFalse();
        assertThat(output.negotiate(false)).isFalse();
        assertThatThrownBy(() -> output.negotiate(true))
                .isInstanceOfSatisfying(Fault.class, f -> assertThat(f.status).isEqualTo(406));
        for (String kind :
                List.of(
                        "answer.delta",
                        "citation.added",
                        "step.started",
                        "tool.returned",
                        "reasoning.delta")) assertThat(RunOutput.visible(output, kind)).isFalse();
        var auto = ApiOutput.DEFAULT.forCaller(actor);
        assertThat(auto.negotiate(null)).isTrue();
        assertThat(auto.negotiate(false)).isFalse();
        assertThatThrownBy(
                        () ->
                                new ApiOutput(SSE, OFF, OFF, FINAL, null)
                                        .forCaller(actor)
                                        .negotiate(false))
                .isInstanceOf(Fault.class);
    }

    @Test
    void eachChannelOnlyControlsItsOwnData() {
        var mixed = new ApiOutput.View(AUTO, FINAL, OFF, STREAM);
        for (String kind :
                List.of(
                        "reasoning.delta",
                        "step.started",
                        "tool.returned",
                        "studio.prepare",
                        "agent.dispatched")) assertThat(RunOutput.visible(mixed, kind)).isFalse();
        for (String kind :
                List.of(
                        "answer.delta",
                        "citation.added",
                        "run.failed",
                        "run.cancelled",
                        "run.completed")) assertThat(RunOutput.visible(mixed, kind)).isTrue();
    }
}
