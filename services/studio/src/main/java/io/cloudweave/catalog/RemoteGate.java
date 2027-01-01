package io.cloudweave.catalog;

import io.cloudweave.assessment.AdmissionEvidence;
import io.cloudweave.assessment.PinnedJobs;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;
import io.cloudweave.transport.*;
import org.springframework.stereotype.Component;

@Component
public class RemoteGate implements CatalogApi.Gate, ReleasePolicy.Regression, AdmissionEvidence, PinnedJobs {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 18000, url = "${cw.rpc.evaluation:}")
    private io.cloudweave.domain.v1.Evaluations evaluationsStub;
    private final Channel channel;

    private final JdbcTemplate db;

    public RemoteGate(Channel channel, JdbcTemplate db) {
        this.channel = channel;
        this.db = db;
    }

    @Override
    public boolean prepare(Actor actor, String key, long revision, Long version) {
        var request = new Messages.Prepare(Subject.of(actor), key, revision, version);
        return channel.read(evaluationsStub.prepare(channel.request("evaluation.prepare", request)), Boolean.class);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void verify(Actor actor, String key, UUID candidate) {
        // The lock survives the remote check until Studio commits. Never wait on an
        // Evaluation transaction which may itself be staging the release in Studio.
        if (!Boolean.TRUE.equals(db.queryForObject(
                "select pg_try_advisory_xact_lock(hashtextextended('cw.regression.' || ?,0))",
                Boolean.class, actor.project())))
            throw Fault.conflict("正在变更回归配置或发布，请稍后重试");
        var query = new AssessmentCalls.Verify(Subject.of(actor), key, candidate);
        var reply = evaluationsStub.verify(channel.request("evaluation.verify", query));
        if (!Boolean.TRUE.equals(channel.read(reply, Boolean.class)))
            throw Fault.conflict("发布回归验证失败");
    }

    @Override
    public void requirePass(Actor actor, Request evidence) {
        var query = new AssessmentCalls.Admission(Subject.of(actor), evidence);
        var reply = evaluationsStub.admission(channel.request("evaluation.admission", query));
        if (!Boolean.TRUE.equals(channel.read(reply, Boolean.class)))
            throw Fault.conflict("影子评测准入验证失败");
    }

    @Override
    public boolean owns(Actor actor, String key, UUID release) {
        var query = new AssessmentCalls.Pinned(Subject.of(actor), key, release);
        var reply = evaluationsStub.pinned(channel.request("evaluation.pinned", query));
        return Boolean.TRUE.equals(channel.read(reply, Boolean.class));
    }
}
