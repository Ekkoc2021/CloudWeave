package io.cloudweave.evaluation;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.*;

/** Explicitly opt individual project rules into stricter detection and/or draft creation. */
@ConfigurationProperties(prefix = "cw.evaluation.quality-loop", ignoreUnknownFields = false)
public record QualityLoop(boolean enabled, List<Guard> rules) {
    public record Guard(String project, UUID rule, boolean perQuestion, boolean autoRegression) {
        public Guard {
            if (project == null || project.isBlank() || rule == null || !(perQuestion || autoRegression))
                throw new IllegalArgumentException("评测闭环需要项目、规则 UUID 和至少一项动作");
        }
    }

    public QualityLoop {
        rules = rules == null ? List.of() : List.copyOf(rules);
        if ((enabled && rules.isEmpty()) || rules.size() > 32
                || rules.stream().map(Guard::rule).distinct().count() != rules.size())
            throw new IllegalArgumentException("启用评测闭环需要 1–32 个互不重复的规则");
    }

    boolean perQuestion(String project, UUID id) {
        return enabled && rules.stream().anyMatch(g -> g.perQuestion()
                && g.rule().equals(id) && g.project().equals(project));
    }

    List<Guard> drafts() {
        return enabled ? rules.stream().filter(Guard::autoRegression).toList() : List.of();
    }
}
