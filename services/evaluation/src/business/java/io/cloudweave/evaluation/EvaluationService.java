package io.cloudweave.evaluation;

import io.cloudweave.catalog.*;
import io.cloudweave.common.*;
import io.cloudweave.evaluation.EvalInputs.*;
import io.cloudweave.evaluation.EvalRecords.*;
import io.cloudweave.identity.*;
import io.cloudweave.runtime.RunStorePort;
import io.cloudweave.tool.ToolApprovalsPort;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.annotation.*;

import java.util.*;

@org.springframework.stereotype.Service
public class EvaluationService {
    private final EvalStore store;
    private final Identities identities;
    private final CatalogPort catalog;
    private final Audit audit;
    private final RunStorePort runs;
    private final ToolApprovalsPort approvals;

    private final int maxActive;
    private final boolean live;

    EvaluationService(
            EvalStore store,
            Identities identities,
            CatalogPort catalog,
            Audit audit,
            RunStorePort runs,
            ToolApprovalsPort approvals,
            @Value("${cw.evaluation.max-active:4}") int maxActive,
            @Value("${cw.evaluation.live-enabled:true}") boolean live) {
        this.store = store;
        this.identities = identities;
        this.catalog = catalog;
        this.audit = audit;
        this.runs = runs;
        this.approvals = approvals;
        if (maxActive < 1 || maxActive > 50) throw new IllegalArgumentException("评测并行任务数应为 1–50");
        this.maxActive = maxActive;
        this.live = live;
    }

    void check(Actor a) {
        a.manage();
        if (a.channel() == MemberProfile.Channel.DELEGATED) throw Fault.forbidden();
        identities.fresh(a);
    }

    private int offset(int start) {
        if (start < 0) throw Fault.invalid("无效偏移量");
        return start;
    }

    public List<Suite> list(Actor a, int offset) {
        check(a);
        return store.suites(a, offset(offset));
    }

    @Transactional
    public Suite save(Actor a, Draft draft) {
        check(a);
        var suite = store.insert(a, draft.checked());
        audit.record(a, "evaluation.version", suite.id().toString());
        return suite;
    }

    public List<Job> jobs(Actor a, int offset) {
        check(a);
        return store.jobs(a, offset(offset));
    }

    @Transactional
    public Job start(Actor a, String key, Launch input) {
        return launch(a, key, input, null);
    }

    boolean liveEnabled() {
        return live;
    }

    // Only the release gate calls this method, with a server-staged
    // candidate. No user-supplied launch DTO accepts a release ID.
    @Transactional(propagation = Propagation.MANDATORY)
    public Job startRegression(Actor a, String agent, CatalogPort.Published staged, Launch input) {
        a.own();
        if (!agent.equals(input.agentKey()) || staged == null) throw Fault.forbidden();
        return launch(a, "gate-" + UUID.randomUUID(), input, staged);
    }

    private Job launch(Actor a, String key, Launch input, CatalogPort.Published pinned) {
        check(a);
        if (!key.matches("[a-zA-Z0-9._-]{8,100}")) throw Fault.invalid("评测幂等键无效");
        if (input.suiteId() == null) throw Fault.invalid("请选择题集版本");
        var suite = store.suite(a, input.suiteId());
        var launch = input.checked(suite.questions());
        var old = store.previous(a, key, launch);
        if (old.isPresent()) return old.get();
        if (suite.policy().requiredMetrics().contains("judge") && launch.judgeKey() == null)
            throw Fault.invalid("题集要求独立裁判，请选择在线评测与裁判应用");
        UUID release = null, judge = null;
        if (!launch.replay()) {
            if (!live) throw Fault.forbidden();
            if (suite.policy().requiredMetrics().contains("memory"))
                throw Fault.invalid("独立在线评测不读取个人记忆。请使用有记忆轨迹的回放题集");
            var target = pinned != null ? pinned : catalog.version(a, launch.agentKey(), null);
            if (target.spec().delegate() != null) throw Fault.invalid("评测助手不可异步委派");
            if (target.spec().usesTools())
                approvals.requireUnattended(
                        a, launch.agentKey(), target.spec(),
                        suite.questions().stream().map(EvalModel.Question::inputs).toList());
            release = target.id();
            if (launch.judgeKey() != null) {
                var version = catalog.version(a, launch.judgeKey(), null);
                if (version.spec().mode() != AgentSpec.Mode.CHAT || version.spec().studio() != null)
                    throw Fault.invalid("独立裁判须选择不带工作台扩展的 CHAT 版本");
                judge = version.id();
            }
        }
        var job = store.submit(a, key, launch, suite.questions().size(), release, judge, maxActive);
        audit.record(a, "evaluation.submit", job.id().toString());
        return job;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Detail detail(Actor a, UUID id) {
        check(a);
        return readJob(a, store.job(a, id, false));
    }

    // Requesting a model judge opts into its gate even when the suite only requires rules.
    private EvalModel.Policy effectivePolicy(Actor actor, Job job) {
        var p = store.suite(actor, job.suiteId()).policy();
        return job.judgeKey() == null ? p : p.withJudge();
    }

    Detail readJob(Actor a, Job j) {
        if (j.live()) {
            catalog.version(a, j.agentKey(), j.releaseId());
            if (j.judgeKey() != null) catalog.version(a, j.judgeKey(), j.judgeReleaseId());
        }
        var samples = store.samples(j.id());
        if (j.complete() && samples.size() != j.total()) throw Fault.conflict("评测明细不完整");
        return new Detail(
                j,
                samples,
                j.complete() ? EvalReports.summarize(samples, effectivePolicy(a, j)) : null,
                store.reviews(j.id()));
    }

    @Transactional
    public Detail cancel(Actor a, UUID id) {
        check(a);
        var job = store.job(a, id, true);
        var open = store.unfinished(store.cursor(id));
        if (open.isPresent()) {
            var w = open.get();
            UUID active = w.judge() != null ? w.judge() : w.target();
            if (active != null) runs.cancel(a, active);
            store.finish(id, "CANCELLED", null);
            audit.record(a, "evaluation.cancel", id.toString());
            job = store.job(a, id, false);
        }
        return readJob(a, job);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public EvalReports.Comparison compare(Actor a, UUID id, UUID baseline) {
        check(a);
        if (id.equals(baseline)) throw Fault.invalid("请选择不同的基线");
        var before = store.job(a, baseline, false);
        var after = store.job(a, id, false);
        if (!before.complete()
                || !after.complete()
                || !before.suiteId().equals(after.suiteId())
                || !before.sameSource(after)
                || !Objects.equals(before.judgeReleaseId(), after.judgeReleaseId()))
            throw Fault.conflict("仅可对比同题集版本、采集模式及裁判版本的两个完成批次");
        return EvalReports.compare(
                readJob(a, before).samples(),
                readJob(a, after).samples(),
                effectivePolicy(a, after));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public EvalTrends.Result insights(Actor a, EvalTrends.Request request) {
        check(a);
        var jobs = request.jobs().stream().map(id -> store.job(a, id, false)).toList();
        Job first = jobs.getFirst();
        if (jobs.stream()
                .anyMatch(
                        j ->
                                !j.complete()
                                        || !j.suiteId().equals(first.suiteId())
                                        || !first.sameSource(j)
                                        || !Objects.equals(
                                                j.judgeReleaseId(), first.judgeReleaseId())))
            throw Fault.conflict("请选择题集、采集方式、裁判版本都一致的完成批次");
        return EvalTrends.analyze(request, jobs.stream().map(job -> readJob(a, job)).toList());
    }

    @Transactional
    public Review review(Actor a, UUID id, Decision d) {
        check(a);
        if (d.baseline() == null
                || !("ACCEPT".equals(d.decision()) || "REWORK".equals(d.decision())))
            throw Fault.invalid("请选择基线与复核结论");
        EvalInputs.required(d.note(), 1000);
        var result = compare(a, id, d.baseline());
        if (!result.passed() && "ACCEPT".equals(d.decision())) throw Fault.conflict("对比未通过，只能记录返工");
        var review = store.review(id, d);
        audit.record(a, "evaluation.review", id + "/" + d.decision());
        return review;
    }
}
