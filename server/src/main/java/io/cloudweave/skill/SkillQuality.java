package io.cloudweave.skill;

import io.cloudweave.catalog.StudioSpec.Learning;
import io.cloudweave.common.*;

import jakarta.validation.constraints.*;

import java.text.Normalizer;
import java.util.*;

/** Labels live on the grading side. An unexpected route is never a correct abstention. */
final class SkillQuality {
    record Example(@NotBlank @Size(max = 400) String question, @NotNull Boolean apply) {}

    record Score(
            int cases,
            int correct,
            int hits,
            int misses,
            int falsePositives,
            int invalid,
            int percent,
            boolean passed) {}

    record Result(
            UUID exam, UUID runId, int approvals, int required, int unresolved, Score score) {}

    private SkillQuality() {}

    static String canonical(String q) {
        return Normalizer.normalize(q, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT)
                .replaceAll("(?U)\\s+", "");
    }

    static void validate(List<Example> examples, Learning rules) {
        long positives = examples.stream().filter(Example::apply).count();
        if (examples.size() < rules.minCases()
                || examples.size() > 12
                || positives < 2
                || examples.size() - positives < 2) throw Fault.invalid("题量不足或超限，至少两道适用、两道不适用");
        var keys = new HashSet<String>();
        for (var item : examples) {
            String key = canonical(item.question());
            if (key.isBlank() || !keys.add(key)) throw Fault.invalid("题集含空题或重复题");
        }
    }

    static Score grade(Learning plan, String path, Boolean[] expected, String[] actual) {
        int n = expected.length, hit = 0, miss = 0, fp = 0, invalid = 0;
        for (int i = 0; i < n; i++) {
            String prediction = i < actual.length ? actual[i] : null;
            if (!path.equals(prediction) && !"".equals(prediction)) invalid++;
            else if (expected[i]) {
                if (path.equals(prediction)) hit++;
                else miss++;
            } else if (!"".equals(prediction)) fp++;
        }
        if (actual.length > n) invalid += actual.length - n;
        int correct = Math.max(0, n - miss - fp - invalid);
        return new Score(
                n,
                correct,
                hit,
                miss,
                fp,
                invalid,
                correct * 100 / n,
                invalid == 0
                        && fp == 0
                        && hit > 0
                        && n >= plan.minCases()
                        && correct * 100 >= n * plan.minPercent());
    }
}
