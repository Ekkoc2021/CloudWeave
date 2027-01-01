package io.cloudweave.skill;

public interface Compaction {
    record Result(String text, int original, int retained) {}
    Result preview(String text);
}
