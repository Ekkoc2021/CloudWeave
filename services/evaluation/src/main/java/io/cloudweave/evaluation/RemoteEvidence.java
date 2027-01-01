package io.cloudweave.evaluation;

import io.cloudweave.assessment.ActiveProbes;
import io.cloudweave.assessment.CandidateDirectory;
import io.cloudweave.assessment.UsageEvidence;
import io.cloudweave.identity.Actor;
import io.cloudweave.transport.AssessmentCalls;
import io.cloudweave.transport.Channel;
import io.cloudweave.transport.Subject;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Only domain-owned projections are returned. A failed RPC cannot turn into a pass. */
@Component
public class RemoteEvidence implements ActiveProbes, CandidateDirectory, UsageEvidence {
    @DubboReference(protocol = "tri", scope = "remote", cluster = "failfast", check = false,
            retries = 0, timeout = 9000, url = "${cw.rpc.studio:}")
    private io.cloudweave.domain.v1.Releases releases;

    @DubboReference(protocol = "tri", scope = "remote", cluster = "failfast", check = false,
            retries = 0, timeout = 9000, url = "${cw.rpc.runtime:}")
    private io.cloudweave.domain.v1.Runs runs;

    @DubboReference(protocol = "tri", scope = "remote", cluster = "failfast", check = false,
            retries = 0, timeout = 9000, url = "${cw.rpc.model:}")
    private io.cloudweave.domain.v1.Models models;

    private final Channel channel;

    public RemoteEvidence(Channel channel) {
        this.channel = channel;
    }

    @Override
    public State state(Actor actor, String key) {
        var call = new AssessmentCalls.Candidate(Subject.of(actor), key);
        return channel.read(releases.candidate(channel.request("studio.candidate", call)), State.class);
    }

    @Override
    public int inFlight(Actor actor, UUID retry) {
        var call = new AssessmentCalls.ProbeCount(Subject.of(actor), retry);
        return channel.read(runs.probeCount(channel.request("runtime.probeCount", call)), Integer.class);
    }

    @Override
    public List<Charge> read(Actor actor, Set<UUID> ids) {
        var call = new AssessmentCalls.Charges(Subject.of(actor), ids);
        return List.of(channel.read(models.charges(channel.request("model.charges", call)), Charge[].class));
    }
}
