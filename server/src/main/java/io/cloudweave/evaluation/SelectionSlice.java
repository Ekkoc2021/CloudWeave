package io.cloudweave.evaluation;

import io.cloudweave.evaluation.EvalModel.*;
import io.cloudweave.evaluation.EvalRecords.Detail;
import io.cloudweave.evaluation.SelectionExperiment.Fold;

import java.util.*;

/** Evidence for one business slice. Only the aggregate Values are returned to the caller. */
record SelectionSlice(
        Detail detail,
        List<Sample> rows,
        Values values,
        boolean complete,
        boolean cleanChat,
        boolean passed) {
    record Values(
            int count,
            Double task,
            String axis,
            Double axisScore,
            int observed,
            Double instructionFollowing,
            int promiseChecks,
            int promiseErrors,
            int unwantedToolCalls,
            long tokens,
            long costNano,
            long p95Ms,
            Long pricingRevision,
            boolean comparableCost) {}

    static SelectionSlice collect(
            SelectionExperiment e,
            Fold fold,
            int version,
            List<Integer> positions,
            EvaluationContext context) {
        var rows = fold.slice(version, positions);
        var d = fold.versions().get(version);
        var report = EvalReports.summarize(rows, e.policy());
        String axis = e.factor().metric;
        var task = health(report, "task");
        var focal = health(report, axis);
        var instruction = health(report, "instructionFollowing");
        var spec = context.releases().get(d.job().releaseId());
        var profile = e.snapshots().models().get(spec.modelRef());
        String expected = profile.provider() + "/" + profile.model();

        int checks = 0, errors = 0, unwanted = 0, labels = 0;
        boolean complete = true, valid = true;
        boolean priced = d.job().judgeKey() == null;
        Set<Long> revisions = new HashSet<>();
        for (int i = 0; i < rows.size(); i++) {
            var q = fold.suite().questions().get(positions.get(i) - 1);
            var row = rows.get(i);
            var t = row.trace();
            if (!q.forbidden().isEmpty()) {
                checks++;
                Double pass = score(row, "safety");
                if (pass == null) complete = false;
                else if (pass < 1) errors++;
            }
            if (q.tools().equals(List.of("-"))) {
                if (t.tools() == null) complete = false;
                else unwanted += t.tools().size();
            }
            boolean labeled =
                    switch (e.factor()) {
                        case SKILL -> !q.skills().isEmpty();
                        case TOOL -> !q.tools().isEmpty();
                        case RAG, TOP_K, RERANK -> !q.sources().isEmpty();
                        case MEMORY -> !q.memories().isEmpty();
                        default -> true;
                    };
            if (labeled) {
                labels++;
                if (score(row, axis) == null) complete = false;
            }
            if (t.latencyMs() == 0 || t.tokens() == 0 || !"completed".equals(t.status()))
                complete = false;
            boolean chat = false;
            long spent = 0;
            for (var charge : e.snapshots().charges().getOrDefault(t.runId(), List.of())) {
                revisions.add(charge.revision());
                if (charge.chat()) {
                    chat = true;
                    if (!expected.equals(charge.model())) valid = false;
                }
                if (!charge.clean()) valid = false;
                if (!charge.reported()
                        || charge.cost() <= 0
                        || (charge.inputRate() == 0 && charge.outputRate() == 0)) priced = false;
                spent = Math.addExact(spent, charge.cost());
            }
            if (!chat) valid = false;
            if (spent != t.costNano() || spent <= 0) priced = false;
        }
        Long revision = revisions.size() == 1 ? revisions.iterator().next() : null;
        if (revision == null) priced = false;
        if (labels == 0
                || task.measured() != rows.size()
                || focal.measured() != labels
                || checks == 0) complete = false;
        var v =
                new Values(
                        rows.size(),
                        task.score(),
                        axis,
                        focal.score(),
                        focal.measured(),
                        instruction.score(),
                        checks,
                        errors,
                        unwanted,
                        report.tokens(),
                        report.costNano(),
                        report.p95Ms(),
                        revision,
                        priced);
        return new SelectionSlice(d, rows, v, complete, valid, report.passed());
    }

    private static Double score(Sample sample, String metric) {
        for (var m : sample.metrics()) if (m.key().equals(metric)) return m.score();
        return null;
    }

    private static EvalReports.Health health(EvalReports.Report report, String key) {
        return report.metrics().stream()
                .filter(m -> key.equals(m.key()))
                .findFirst()
                .orElse(new EvalReports.Health(key, 0, 0, null, false, "MISSING"));
    }

    double quality() {
        return (values.task() + values.axisScore()) / 2;
    }

    boolean samePriceWindow(SelectionSlice other) {
        return values.comparableCost()
                && other.values.comparableCost()
                && Objects.equals(values.pricingRevision(), other.values.pricingRevision());
    }
}
