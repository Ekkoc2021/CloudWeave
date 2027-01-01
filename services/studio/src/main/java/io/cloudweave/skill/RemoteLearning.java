package io.cloudweave.skill;

import io.cloudweave.domain.v1.Runs;
import io.cloudweave.identity.Actor;
import io.cloudweave.runtime.LearningRuns;
import io.cloudweave.transport.Channel;
import io.cloudweave.transport.RunCalls;
import io.cloudweave.transport.Subject;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@Component
class RemoteLearning implements LearningRuns {
    @DubboReference(protocol = "tri", scope = "remote", cluster = "failfast", check = false,
            retries = 0, timeout = 14000, url = "${cw.rpc.runtime:}")
    private Runs runs;

    private final Channel channel;

    RemoteLearning(Channel channel) {
        this.channel = channel;
    }

    @Override
    public List<Sample> recent(Actor actor, String key, UUID release, Cursor after) {
        var query = new RunCalls.Learning(Subject.of(actor), key, release, after);
        return List.of(channel.read(runs.learning(channel.request("runtime.learning", query)), Sample[].class));
    }

    @Override
    public List<Result> results(Actor actor, String key, UUID release, Map<UUID, UUID> exams, boolean details) {
        var query = new RunCalls.Exams(Subject.of(actor), key, release, exams, details);
        return List.of(channel.read(runs.examResults(channel.request("runtime.examResults", query)), Result[].class));
    }

    @Override
    public boolean overlaps(Actor actor, String key, UUID release, List<String> canonical) {
        var query = new RunCalls.Overlaps(Subject.of(actor), key, release, canonical);
        return channel.read(runs.overlaps(channel.request("runtime.overlaps", query)), Boolean.class);
    }

    @Override
    public Learned learned(Actor actor, UUID run) {
        var query = new RunCalls.Item(Subject.of(actor), run);
        return channel.read(runs.learned(channel.request("runtime.learned", query)), Learned.class);
    }
}
