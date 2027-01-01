package io.cloudweave.identity;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.IdentityMessages.Entry;
import io.cloudweave.transport.Subject;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class IdentityBoundaryTest {
    private final Identities iam = mock(Identities.class);

    @Test
    void projectedRightsSurviveJsonOnlyForExplicitReadOnlyValidators() throws Exception {
        var rights = new Rights(Set.of("desk"), Set.of("kb/doc"), Set.of("lookup/WO-1"));
        var preview = new Actor("line", "preview", "operator", false, rights.agents(), rights.libraries(),
                MemberProfile.Role.VIEWER, MemberProfile.Channel.KEY, false, 2, Instant.EPOCH, rights);
        var json = new ObjectMapper().findAndRegisterModules();
        var subject = json.readValue(json.writeValueAsBytes(Subject.of(preview)), Subject.class);
        assertEquals(preview, subject.readOnly(iam));
        assertThrows(Fault.class, () -> subject.resolve(iam));
        assertThrows(Fault.class, () -> new Subject("line", "web", "operator", null,
                subject.preview()).readOnly(iam));
        verifyNoInteractions(iam);
    }

    @Test
    void liveGrantIsReloadedRatherThanCopied() {
        var actor = new Actor("line", "console", "operator", true, Set.of(), Set.of());
        var request = Subject.of(actor);
        assertNull(request.preview());
        when(iam.resolve("line", "console", "operator", null)).thenThrow(Fault.forbidden());
        assertThrows(Fault.class, () -> request.readOnly(iam));
        assertThrows(Fault.class, () -> request.resolve(iam));
        verify(iam, times(2)).resolve("line", "console", "operator", null);
    }

    @Test
    void deliveryFailureKeepsSameAuditEventUntilAcknowledged() {
        var db = mock(JdbcTemplate.class);
        var client = mock(IdentityClient.class);
        var audit = new AuditPublisher(db, client, true);
        var entry = new Entry(UUID.randomUUID(), "line", "client", "operator", "ticket.transition", "WO-1");
        when(db.query(contains("from cw_audit_outbox"), org.mockito.ArgumentMatchers.<RowMapper<Entry>>any()))
                .thenReturn(List.of(entry));
        doThrow(new IllegalStateException("test")).doNothing().when(client).append(entry);
        audit.flush();
        verify(db, never()).update(contains("delete from"), any(UUID.class));
        audit.flush();
        verify(client, times(2)).append(entry);
        verify(db).update("delete from cw_audit_outbox where id=?", entry.id());
    }
}
