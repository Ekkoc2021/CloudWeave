package io.cloudweave.skill;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import io.cloudweave.runtime.LearningRuns;
import io.cloudweave.runtime.LearningRuns.Sample;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.*;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CandidateProjectionTest {
    private final Actor owner = new Actor("metro", "console", "admin", true, Set.of(), Set.of());
    private final UUID release = UUID.randomUUID();
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final LearningRuns runs = mock(LearningRuns.class);
    private final CandidateQuery query = new CandidateQuery(db, null, null, null, runs);
    private final List<Sample> rows = IntStream.range(0, 2500).mapToObj(i ->
            new Sample(new UUID(0, i), "lookup,inspect", "author", Instant.EPOCH)).toList();

    @Test
    void complaintsAreRemovedBeforeTheLimitAndCursorPreservesTies() {
        when(runs.recent(eq(owner), eq("line"), eq(release), any())).thenAnswer(call -> {
            LearningRuns.Cursor cursor = call.getArgument(3);
            int first = cursor == null ? 0 : (int) cursor.id().getLeastSignificantBits() + 1;
            return rows.subList(first, Math.min(first + LearningRuns.PAGE, rows.size()));
        });
        var dropped = rows.subList(0, 100).stream().map(Sample::id).toList();
        when(db.queryForList(contains("state='CONFIRMED'"), eq(UUID.class), eq(owner.project()),
                eq(release), any(UUID[].class))).thenReturn(dropped);
        var actual = query.samples(owner, "line", release);
        assertEquals(rows.subList(100, 2100), actual);
        verify(runs, times(5)).recent(eq(owner), eq("line"), eq(release), any());
    }

    @Test
    void missingOrStuckSourceFailsClosed() {
        when(runs.recent(eq(owner), eq("line"), eq(release), any()))
                .thenReturn(rows.subList(0, LearningRuns.PAGE));
        assertThrows(Fault.class, () -> query.samples(owner, "line", release));
    }
}
