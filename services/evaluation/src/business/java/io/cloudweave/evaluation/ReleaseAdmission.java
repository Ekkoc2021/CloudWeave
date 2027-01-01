package io.cloudweave.evaluation;

import io.cloudweave.catalog.CatalogPort;
import io.cloudweave.common.*;
import io.cloudweave.identity.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

import java.time.*;
import java.util.*;

/** Read-only release evidence. No request-supplied thresholds or self-reported results. */
@Service
class ReleaseAdmission {
    record Request(UUID plan, UUID baseline, UUID candidate, UUID suite, UUID release) {}

    record Verdict(
            boolean passed,
            List<String> blockers,
            int verifiedRuns,
            int minimumRuns,
            int maxAgeHours,
            Instant checkedAt) {}

    private final EvaluationService evaluations;
    private final ContinuousEvaluation plans;
    private final CatalogPort catalog;
    private final Identities identities;
    private final int minRuns;
    private final int maxAge;

    ReleaseAdmission(
            EvaluationService evaluations,
            ContinuousEvaluation plans,
            CatalogPort catalog,
            Identities identities,
            @Value("${cw.evaluation.admission-min-runs:3}") int minRuns,
            @Value("${cw.evaluation.admission-max-hours:24}") int maxAge) {
        this.evaluations = evaluations;
        this.plans = plans;
        this.catalog = catalog;
        this.identities = identities;
        if (minRuns < 2 || minRuns > 96 || maxAge < 1 || maxAge > 720)
            throw new IllegalArgumentException("准入次数或有效期越界");
        this.minRuns = minRuns;
        this.maxAge = maxAge;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Verdict check(Actor a, Request input) {
        return check(a, input, null);
    }

    // The release gate supplies the stable version from the locked deployment, never from HTTP.
    Verdict check(Actor a, Request input, UUID stable) {
        evaluations.check(a);
        if (input.plan == null
                || input.baseline == null
                || input.candidate == null
                || input.suite == null
                || input.release == null
                || input.candidate.equals(input.baseline))
            throw Fault.invalid("核对计划、基线、候选、题集与发布标识");
        var plan = plans.snapshot(input.plan, a.project());
        if (!plan.creator().owns(a)) throw Fault.missing();
        var initial = evaluations.detail(a, input.baseline);
        if (stable != null && !stable.equals(initial.job().releaseId()))
            throw Fault.conflict("基线未绑定当前线上版本");
        var candidate = evaluations.detail(a, input.candidate);
        var job = candidate.job();
        var now = Instant.now();
        var cutoff = now.minus(Duration.ofHours(maxAge));
        var reasons = new ArrayList<String>();
        if (!initial.job().live()
                || !initial.job().complete()
                || !job.live()
                || !job.complete()
                || !input.suite.equals(job.suiteId())
                || !input.suite.equals(initial.job().suiteId())
                || !input.release.equals(job.releaseId())
                || !input.candidate.equals(plan.spec().baseline()))
            throw Fault.conflict("需要绑定候选批次的计划、对应的在线版本及同题集的完成基线");
        if (!initial.report().passed()
                || !candidate.report().passed()
                || !evaluations.compare(a, input.candidate, input.baseline).passed())
            reasons.add("原门禁或配对对比未通过");
        var decisions =
                candidate.reviews().stream()
                        .filter(r -> input.baseline.equals(r.baseline()))
                        .toList();
        if (decisions.size() != 1 || !"ACCEPT".equals(decisions.getFirst().decision()))
            reasons.add("未对指定基线给出唯一通过结论");
        if (!catalog.version(a, job.agentKey(), null).id().equals(job.releaseId())
                || job.judgeKey() != null
                        && !catalog.version(a, job.judgeKey(), null)
                                .id()
                                .equals(job.judgeReleaseId())) reasons.add("当前目标或裁判已换版");
        if (!fresh(job.finishedAt(), cutoff, now)) reasons.add("候选批次不在有效期内");
        int verified = 0;
        if (!"DONE".equals(plan.state())
                || plan.notice() != null
                || plan.running()
                || plan.lastJob() == null
                || plan.reviewer() == null
                || plan.reviewer().user().equals(a.user())
                || plan.tokens() > plan.spec().tokenBudget()
                || plan.launched() != plan.spec().slots()
                || plan.spec().samplePercent() != 100
                || plan.launched() < minRuns) {
            reasons.add("需要独立审批、全量完成且无告警的重复试验");
        } else {
            var reviewer = plan.reviewer().resolve(identities);
            evaluations.check(reviewer);
            reviewer.own();
            var last = evaluations.detail(a, plan.lastJob());
            if (!last.job().complete()
                    || !last.report().passed()
                    || !input.release.equals(last.job().releaseId())
                    || !input.suite.equals(last.job().suiteId())
                    || !fresh(last.job().finishedAt(), cutoff, now)) reasons.add("最终复测无效");
            else verified = plan.launched();
        }
        return new Verdict(reasons.isEmpty(), List.copyOf(reasons), verified, minRuns, maxAge, now);
    }

    private boolean fresh(Instant at, Instant cutoff, Instant now) {
        return at != null && !at.isBefore(cutoff) && !at.isAfter(now.plusSeconds(30));
    }
}
