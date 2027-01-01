package io.cloudweave.governance;

import org.springframework.stereotype.Component;

/** In V42 the meter reads the version registry in the same database. */
@Component
record LocalQuotaPolicy(QuotaWindows windows, WindowAudit audit) implements QuotaPolicyGuard {
    @Override
    public void check(String project, Quota quota) {
        if (windows.effective(quota) == WindowMode.SECOND) audit.requireConsistent(project);
    }

    @Override
    public void projectRate(String project, long revision, Quota quota) {
        // No projection exists in the single-store assembly.
    }
}
