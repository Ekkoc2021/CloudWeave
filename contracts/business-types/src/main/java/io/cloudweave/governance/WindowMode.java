package io.cloudweave.governance;

/** Serialized quota-window policy. Keep the values stable across all service versions. */
public enum WindowMode {
    DIRECT,
    VERIFY,
    SECOND
}
