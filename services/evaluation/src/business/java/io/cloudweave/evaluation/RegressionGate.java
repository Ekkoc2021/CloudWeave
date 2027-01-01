package io.cloudweave.evaluation;

import io.cloudweave.catalog.*;
import io.cloudweave.common.*;
import io.cloudweave.evaluation.EvalInputs.Launch;
import io.cloudweave.evaluation.EvalRecords.*;
import io.cloudweave.evaluation.RegressionContract.*;
import io.cloudweave.evaluation.RegressionRules.Rule;
import io.cloudweave.assessment.CandidateDirectory;
import io.cloudweave.identity.Actor;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

import java.time.*;
import java.util.*;

/**
 * The first publish request can enqueue a real evaluation, but cannot change routing.
 * Every switch re-reads its evidence under the same project and agent locks as deployment.
 * A failed job stays failed until the owner explicitly retries it or changes the candidate.
 */
@Service
class RegressionGate implements ReleasePolicyPort.Regression {
    private final EvaluationService evaluations;
    private final EvalStore jobs;
    private final RegressionRules rules;
    private final CatalogPort catalog;
    private final CandidateDirectory candidates;
    private final Audit audit;

    RegressionGate(
            EvaluationService evaluations,
            EvalStore jobs,
            RegressionRules rules,
            CatalogPort catalog,
            CandidateDirectory candidates,
            Audit audit) {
        this.evaluations = evaluations;
        this.jobs = jobs;
        this.rules = rules;
        this.catalog = catalog;
        this.candidates = candidates;
        this.audit = audit;
    }

    private void owner(Actor a, String key) {
        a.own();
        evaluations.check(a);
        Json.key(key);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public View inspect(Actor a, String key) {
        owner(a, key);
        return status(a, key, catalog.draft(a, key), rules.current(a, key), false);
    }

    @Transactional
    public View bind(Actor a, String key, Bind input) {
        owner(a, key);
        rules.lock(a);
        var draft = catalog.draft(a, key);
        var deployment = state(a, key, draft.deploymentVersion());
        if (deployment.rolling()) throw Fault.conflict("灰度中请先停止灰度再修改回归策略");
        Rule old = rules.current(a, key);
        if (old.revision() != input.expectedRevision()) throw Fault.conflict("回归策略已变化，请刷新");
        if (input.enabled() && input.suiteId() == null) throw Fault.invalid("请选择本人的题集版本");
        Rule rule = new Rule(
                old.revision() + 1, input.enabled(), a.client(), a.user(),
                input.enabled() ? input.suiteId() : null,
                input.enabled() ? input.judgeKey() : null,
                input.maxAgeMinutes() == null ? 60 : input.maxAgeMinutes(), null, null);
        var result = status(a, key, draft, rule, true);
        if (result.state().equals("NOT_READY")) throw Fault.invalid(result.reason());
        rules.save(a, key, rule);
        audit.record(a, rule.enabled() ? "agent.regression_bound" : "agent.regression_disabled",
                key + "/" + rule.revision() + (rule.enabled() ? "/" + rule.suite() : ""));
        return result;
    }

    @Transactional
    public View start(Actor a, String key, Start request) {
        return submit(a, key, request.revision(), request.expectedDeploymentVersion(),
                request.expectedRevision(), true);
    }

    @Override
    @Transactional
    public boolean prepare(Actor a, String key, long revision, Long deploymentVersion) {
        a.manage();
        Json.key(key);
        if (!rules.current(a, key).enabled()) return false;
        // Replaying a completed publish must not incur new evaluation costs. The
        // actual deployment transaction still checks revision, identity and routing.
        var current = catalog.draft(a, key);
        if (current.activeId() != null && current.activeId().equals(candidate(a, key, revision)))
            return false;
        var view = submit(a, key, revision, deploymentVersion, null, false);
        return switch (view.state()) {
            case "QUEUED", "RUNNING" -> true;
            case "PASSED", "OFF" -> false;
            default -> throw blocked(view);
        };
    }

    private View submit(
            Actor a, String key, long revision, Long deploymentVersion,
            Long expectedRule, boolean explicit) {
        owner(a, key);
        if (deploymentVersion == null) throw Fault.conflict("绑定回归后请提供线上状态版本");
        rules.submission(a, key);
        rules.lock(a);
        var state = state(a, key, deploymentVersion);
        Rule rule = rules.current(a, key);
        if (expectedRule != null && expectedRule != rule.revision())
            throw Fault.conflict("回归策略已变化，请刷新");
        var draft = catalog.draft(a, key);
        if (draft.revision() != revision || state.revision() != revision
                || state.deploymentVersion() != draft.deploymentVersion())
            throw Fault.conflict("请重新加载草稿");
        if (!explicit && state.rolling()) throw Fault.conflict("灰度期间请通过灰度晋级");
        View view = status(a, key, draft, rule, true);
        switch (view.state()) {
            case "OFF", "OTHER_OWNER", "NOT_READY" -> throw blocked(view);
            case "QUEUED", "RUNNING", "PASSED" -> { return view; }
            case "FAILED" -> {
                if (!explicit) throw blocked(view);
            }
            case "READY", "EXPIRED" -> { /* enqueue below */ }
            default -> throw blocked(view);
        }
        var candidate = catalog.stage(a, key, revision);
        var pinned = new CatalogPort.Published(candidate.id(), draft.spec());
        var job = evaluations.startRegression(a, key, pinned,
                new Launch(rule.suite(), "发布回归 " + key, key, rule.judge(), null, 1));
        rules.attach(a, key, rule, job.id(), draft.activeId());
        audit.record(a, "agent.regression_queued", key + "/" + rule.revision() + "/" + job.id());
        return view(a, draft, rule, "QUEUED", "已锁定候选版本，等待评测执行", job, null);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void verify(Actor a, String key, UUID candidate) {
        // Single-process deployment joins the publishing transaction.
        rules.lock(a);
        verifyLocked(a, key, candidate);
    }

    // A signed Studio call already holds the guard in its transaction. Never reacquire it over RPC.
    @Transactional
    public void verifyLocked(Actor a, String key, UUID candidate) {
        var rule = rules.current(a, key);
        if (!rule.enabled()) return;
        owner(a, key);
        var draft = catalog.draft(a, key);
        var view = status(a, key, draft, rule, true);
        if (!view.passed()) throw blocked(view);
        if (!candidate.equals(candidate(a, key, draft.revision())))
            throw Fault.conflict("候选版本与回归版本不一致");
        audit.record(a, "agent.regression_verified", key + "/" + candidate + "/" + view.jobId());
    }

    private CandidateDirectory.State state(Actor actor, String key, long version) {
        var state = candidates.state(actor, key);
        if (state.deploymentVersion() != version)
            throw Fault.conflict("线上部署状态已变化，请刷新");
        return state;
    }

    private UUID candidate(Actor actor, String key, long revision) {
        var state = candidates.state(actor, key);
        return revision == state.revision() ? state.candidate() : null;
    }

    private static Fault blocked(View view) {
        var code = switch (view.state()) {
            case "QUEUED", "RUNNING" -> "REGRESSION_PENDING";
            case "FAILED" -> "REGRESSION_FAILED";
            default -> "REGRESSION_REQUIRED";
        };
        return new Fault(409, code, view.reason());
    }

    private View status(Actor a, String key, CatalogPort.Draft draft, Rule rule, boolean locking) {
        if (!rule.enabled()) return view(a, draft, rule, "OFF", "未启用发布回归", null, null);
        if (!rule.owned(a))
            return view(a, draft, rule, "OTHER_OWNER",
                    "请由绑定题集的原身份操作，或由所有者以自己的题集重新绑定", null, null);
        if (!evaluations.liveEnabled())
            return view(a, draft, rule, "NOT_READY", "部署已禁用 LIVE 评测", null, null);
        var suite = jobs.suite(a, rule.suite());
        if (!rules.latest(a, suite, locking))
            return view(a, draft, rule, "NOT_READY", "题集出现新版本，请重新选择并绑定", null, null);
        String problem = unsupported(draft.spec(), suite, key, rule.judge());
        if (problem != null) return view(a, draft, rule, "NOT_READY", problem, null, null);
        UUID judge = null;
        if (rule.judge() != null) {
            try {
                var model = catalog.availableVersion(a, Json.key(rule.judge()), null);
                if (model.spec().mode() != AgentSpec.Mode.CHAT || model.spec().studio() != null)
                    return view(a, draft, rule, "NOT_READY", "裁判须为无工作台扩展的 CHAT 应用", null, null);
                judge = model.id();
            } catch (Fault e) {
                return view(a, draft, rule, "NOT_READY", "裁判未发布或不可用，请重新选择", null, null);
            }
        }
        var job = rule.job() == null ? null : jobs.job(a, rule.job(), false);
        if (job == null || !job.live() || !key.equals(job.agentKey())
                || !rule.suite().equals(job.suiteId()) || !Objects.equals(rule.judge(), job.judgeKey())
                || !Objects.equals(judge, job.judgeReleaseId())
                || !job.releaseId().equals(candidate(a, key, draft.revision()))
                || !sameBaseline(rule.baseline(), draft.activeId(), job.releaseId()))
            return view(a, draft, rule, "READY", "当前版本尚无有效回归记录，请启动回归", null, null);
        if (job.status().equals("QUEUED") || job.status().equals("RUNNING"))
            return view(a, draft, rule, job.status(), "回归正在执行，完成后请重新发布", job, null);
        if (!job.complete())
            return view(a, draft, rule, "FAILED", "任务失败或被取消，请核对后手动重跑", job, null);
        var report = evaluations.readJob(a, job).report();
        if (!report.passed() || report.completed() != job.total()) {
            var first = report.alerts().isEmpty() ? "存在未完成题目" : report.alerts().getFirst();
            return view(a, draft, rule, "FAILED", "回归未通过，请核对后手动重跑。 " + first, job, null);
        }
        Instant until = job.finishedAt().plus(Duration.ofMinutes(rule.minutes()));
        if (!fresh(job.finishedAt(), until, rules.now()))
            return view(a, draft, rule, "EXPIRED", "回归结果已过期，请重新评测", job, until);
        return view(a, draft, rule, "PASSED", "回归通过，发布时仍核对部署和灰度限制", job, until);
    }

    static String unsupported(AgentSpec spec, Suite suite, String key, String judge) {
        if (spec.delegate() != null) return "在线评测不支持异步委派";
        var metrics = suite.policy().requiredMetrics();
        if (metrics.contains("memory") || suite.questions().stream().anyMatch(q -> q.checks() != null))
            return "本题集需要离线回放，不能用于候选版本在线回归";
        if (judge == null && metrics.contains("judge")) return "题集要求独立裁判";
        if (key.equals(judge)) return "裁判不能使用目标应用";
        return null;
    }

    static boolean sameBaseline(UUID baseline, UUID active, UUID candidate) {
        // Canary weight changes preserve the stable release. An unrelated activation invalidates it.
        return Objects.equals(baseline, active) || candidate.equals(active);
    }

    static boolean fresh(Instant finished, Instant until, Instant now) {
        return !finished.isAfter(now) && now.isBefore(until);
    }

    private View view(Actor a, CatalogPort.Draft draft, Rule rule, String state,
                      String reason, Job job, Instant until) {
        boolean owned = rule.owned(a);
        return new View(rule.revision(), rule.enabled(), owned, evaluations.liveEnabled(),
                owned ? rule.suite() : null, owned ? rule.judge() : null, rule.minutes(),
                draft.revision(), draft.deploymentVersion(), state, reason, job == null ? null : job.id(),
                until, state.equals("PASSED"), job == null ? 0 : job.done(), job == null ? 0 : job.total());
    }
}
