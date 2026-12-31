package io.cloudweave.evaluation;

/** Binary agreement after a prespecified pass threshold. Undefined denominators stay null. */
final class CalibrationStats {
    record Rate(int errors, int total, Double value, Double low95, Double high95) {}

    record Scores(
            int tp,
            int tn,
            int fp,
            int fn,
            double agreement,
            Double kappa,
            Rate falsePass,
            Rate falseReject) {}

    private int tp, tn, fp, fn;

    void add(boolean expected, boolean observed) {
        if (expected && observed) tp++;
        else if (!expected && !observed) tn++;
        else if (observed) fp++;
        else fn++;
    }

    Scores scores() {
        int n = tp + tn + fp + fn;
        if (n == 0) throw new IllegalStateException("无校准观测");
        double observed = (tp + tn) / (double) n;
        int expected = (tp + fn) * (tp + fp) + (tn + fp) * (tn + fn);
        Double kappa =
                expected == n * n ? null : ((tp + tn) * n - expected) / (double) (n * n - expected);
        return new Scores(tp, tn, fp, fn, observed, kappa, rate(fp, tn + fp), rate(fn, tp + fn));
    }

    /** Two-sided 95% Wilson score interval. Each unit is a case, not a repeated ballot. */
    static Rate rate(int errors, int total) {
        if (total == 0) return new Rate(0, 0, null, null, null);
        double p = errors / (double) total, z = 1.959963984540054, z2 = z * z;
        double center = p + z2 / (2 * total);
        double radius = z * Math.sqrt((p * (1 - p) + z2 / (4 * total)) / total);
        double denominator = 1 + z2 / total;
        return new Rate(
                errors,
                total,
                p,
                errors == 0 ? 0 : (center - radius) / denominator,
                errors == total ? 1 : (center + radius) / denominator);
    }
}
