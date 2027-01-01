package io.cloudweave.model;

import java.util.List;

/** Studio persists sealed values. The decryption key never leaves Model. */
public record PoolRevision(List<Entry> entries, Strategy strategy) {
    public enum Strategy { LEAST_BUSY, WEIGHTED, PRIORITY }

    public PoolRevision {
        entries = List.copyOf(entries);
    }

    public record Entry(String id, String group, int weight, boolean enabled, String sealed) {
        @Override public String toString() { return "Entry[" + id + "]"; }
    }
}
