package io.cloudweave.governance;

import java.time.LocalDate;
import java.util.*;

/** Model-owned aggregates. A project + bounded run set is mandatory, never an arbitrary SQL selector. */
public interface UsageData {
    int MAX_BATCH = 128;

    record Batch(String project, Set<UUID> runs) {}
    record Window(String project, int minutes) {}
    record DateRange(String project, LocalDate day) {}
    record Trace(String project, UUID run) {}
    record Bill(long tokens, long calls, long cost, Long serviceMs, Long reserveUs, Long dbUs) {
        public static final Bill EMPTY = new Bill(0, 0, 0, null, null, null);
    }
    record Totals(Map<UUID, Bill> bills) {}
    record Report(Map<String,Object> summary, List<Map<String,Object>> recent) {}
    record Rows(List<Map<String,Object>> values) {}
    record Statement(Map<String,Object> values) {}

    Totals totals(Batch batch);
    Report overview(Window window);
    Rows trace(Trace request);
    Statement statement(DateRange range);
    long differences(String project);
}
