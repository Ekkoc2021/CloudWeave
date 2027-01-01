package io.cloudweave.governance;

/** Validate the rolling window before changing policy, then publish the committed billing version. */
public interface QuotaPolicyGuard {
    void check(String project, Quota quota);

    void projectRate(String project, long revision, Quota quota);
}
