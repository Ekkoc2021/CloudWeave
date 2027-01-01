package io.cloudweave.operations;

import io.cloudweave.operations.WorkFeed.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.*;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class InboxProjectionTest {
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    private final WorkFeed queue = mock(WorkFeed.class);
    private final InboxProjection projection = new InboxProjection(db, manager, Optional.of(queue));
    private final Update removed = new Update(9, "line", "TOOL:example", null);

    @Test
    void wrongSourceCannotAdvanceTheCursor() {
        assertThrows(IllegalArgumentException.class, () -> projection.apply(Source.RUNTIME, removed));
        verifyNoInteractions(db);
    }

    @Test
    void staleReplayDoesNotWriteOrResurrectTheTask() {
        projection.apply(Source.TOOL, new Update(7, "line", "TOOL:example", "{}"));
        verify(db).update(contains("cw_work_cursor"), eq("TOOL"), eq("line"), eq("TOOL:example"), eq(7L));
        verifyNoMoreInteractions(db);
    }

    @Test
    void acknowledgementFollowsTheCursorAndTombstoneCommit() {
        var tx = new SimpleTransactionStatus();
        when(manager.getTransaction(any())).thenReturn(tx);
        when(queue.pull(Source.RUNTIME, 150)).thenReturn(new Batch(List.of()));
        when(queue.pull(Source.TOOL, 150)).thenReturn(new Batch(List.of(removed)));
        when(db.update(contains("cw_work_cursor"), eq("TOOL"), eq("line"), eq("TOOL:example"), eq(9L)))
                .thenReturn(1);
        projection.refresh();
        var order = inOrder(db, manager, queue);
        order.verify(db).update(contains("delete from cw_inbox_task"), eq("line"), eq("TOOL:example"));
        order.verify(manager).commit(tx);
        order.verify(queue).ack(Source.TOOL, List.of(9L));
    }

    @Test
    void malformedSnapshotRollsBackWithoutAcknowledgement() {
        var tx = new SimpleTransactionStatus();
        when(manager.getTransaction(any())).thenReturn(tx);
        when(queue.pull(Source.RUNTIME, 150)).thenReturn(new Batch(List.of()));
        when(queue.pull(Source.TOOL, 150)).thenReturn(
                new Batch(List.of(new Update(9, "line", "TOOL:example", "{}"))));
        when(db.update(contains("cw_work_cursor"), eq("TOOL"), eq("line"), eq("TOOL:example"), eq(9L)))
                .thenReturn(1);
        projection.refresh();
        verify(manager).rollback(tx);
        verify(queue, never()).ack(any(), anyList());
    }
}
