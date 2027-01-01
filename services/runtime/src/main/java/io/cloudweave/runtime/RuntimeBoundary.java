package io.cloudweave.runtime;

import io.cloudweave.catalog.CatalogPort;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.*;
import io.cloudweave.model.*;
import io.cloudweave.reservation.Admission;
import io.cloudweave.transport.*;
import org.springframework.stereotype.Component;

@Component
public class RuntimeBoundary implements Worker.Boundary, RunStore.ReleaseReader {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 9000, url = "${cw.rpc.studio:}")
    private io.cloudweave.domain.v1.Releases releasesStub;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ReleaseSnapshots snapshots;

    private final Channel channel;
    private final IdentityClient identities;
    private final Admission admission;
    private final ModelDirectoryPort models;

    public RuntimeBoundary(Channel channel, IdentityClient identities, Admission admission, ModelDirectoryPort models) {
        this.channel = channel;
        this.identities = identities;
        this.admission = admission;
        this.models = models;
    }

    @Override
    public Actor resolve(Run.Task task) {
        return identities.resolve(new Subject(task.project(), task.client(), task.user(), task.authUntil()));
    }

    @Override
    public CatalogPort.Published release(Actor actor, Run run) {
        return fetch(actor, run.agentKey(), run.releaseId(), false);
    }

    @Override
    public CatalogPort.Published fetch(Actor actor, String key, java.util.UUID id, boolean admission) {
        var pin = snapshots == null || id == null ? null : snapshots.find(actor.project(), key, id);
        String validator = pin == null ? null : ReleaseDigest.of(pin.spec());
        var data = new Messages.Version(Subject.of(actor), key, id, admission, validator);
        var approved = channel.read(releasesStub.version(channel.request("studio.version", data)), CatalogPort.Published.class);
        if (id != null && !id.equals(approved.id())) throw Fault.missing();
        if (approved.spec() == null) {
            if (pin == null) throw Fault.missing();
            return pin;
        }
        if (snapshots != null) snapshots.remember(actor.project(), key, approved);
        return approved;
    }

    @Override
    public void acquire(Execution execution) {
        var actor = execution.actor;
        var run = execution.task.run().runId();
        // Concurrent output capacity, not the metered bill or an estimate of every tool round.
        var profile = models.target(actor, execution.spec.modelRef(), ModelProfile.Kind.CHAT).profile();
        boolean acquired;
        try {
            acquired = admission.acquire(actor.project(), run, profile.maxTokens());
        } catch (RuntimeException failure) {
            var root = failure;
            while (root.getCause() instanceof RuntimeException cause && cause != root) root = cause;
            org.slf4j.LoggerFactory.getLogger(RuntimeBoundary.class)
                    .warn("Admission failed run={} cause={} at={}", run, root.getClass().getSimpleName(),
                            root.getStackTrace().length == 0 ? "-" : root.getStackTrace()[0]);
            throw new Fault(503, "RESERVATION_UNAVAILABLE", "无法确认运行与模型资源预留");
        }
        if (!acquired) throw new Fault(429, "RESERVATION_DENIED", "运行或模型并发额度不足");
    }

    @Override
    public void release(Run.Task task) {
        admission.release(task.project(), task.run().runId());
    }
}
