package io.cloudweave.runtime;

/** Process diagnostics, with the database listener supplied only by Runtime. */
public interface SignalMonitor {
    Object status();
}
