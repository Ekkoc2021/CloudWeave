package io.cloudweave.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.MemberProfile;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RuntimeEvidenceTest {
    private final Actor actor = new Actor("p", "client", "member", true, Set.of(), Set.of());
    private final UUID job = UUID.randomUUID();
    private final UUID run = UUID.randomUUID();
    private final UUID source = UUID.randomUUID();
    private final RunStore store = mock(RunStore.class);
    private final Json json = new Json(new ObjectMapper());
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final io.cloudweave.governance.UsageData usage = mock(io.cloudweave.governance.UsageData.class);
    private final RuntimeEvidence evidence = new RuntimeEvidence(store, db, json, usage);

    private Run state(String status) {
        return new Run(run, null, "agent", UUID.randomUUID(), status, Instant.EPOCH,
                "private-answer", List.of(), null);
    }

    @Test
    void managementGrantOwnershipAndTerminalStateAreRequiredBeforeTheProjection() {
        var viewer = new Actor("p", "client", "member", false, Set.of(), Set.of());
        assertThatThrownBy(() -> evidence.capture(viewer, job, 1, run, false)).isInstanceOf(Fault.class);
        var delegated = new Actor(actor.project(), actor.client(), actor.user(), true, actor.agents(),
                actor.knowledge(), actor.role(), MemberProfile.Channel.DELEGATED, false, 1, null, actor.rights());
        assertThatThrownBy(() -> evidence.capture(delegated, job, 1, run, false)).isInstanceOf(Fault.class);
        assertThatThrownBy(() -> evidence.capture(actor, job, -1, run, false)).isInstanceOf(Fault.class);
        verifyNoInteractions(store);
        when(store.require(actor, run)).thenReturn(state("running")).thenThrow(Fault.missing());
        assertThatThrownBy(() -> evidence.capture(actor, job, 1, run, false))
                .isInstanceOfSatisfying(Fault.class, f -> assertThat(f.status).isEqualTo(409));
        assertThatThrownBy(() -> evidence.capture(actor, job, 1, run, false))
                .isInstanceOfSatisfying(Fault.class, f -> assertThat(f.status).isEqualTo(404));
        verifyNoInteractions(db, usage);
    }

    @Test
    void noMatchingTaskCannotFallBackToRunIdOnly() {
        when(store.require(actor, run)).thenReturn(state("completed"));
        assertThatThrownBy(() -> evidence.capture(actor, job, 1, run, true))
                .isInstanceOfSatisfying(Fault.class, f -> assertThat(f.status).isEqualTo(404));
        verify(db).query(contains("r.idem_key=?"), any(RowMapper.class), eq(true), eq(run),
                eq(actor.project()), eq(actor.client()), eq(actor.user()), eq("ej:" + job + ":1"));
    }

    @Test
    void rowMapperKeepsOrderingAndDuplicateSignalsWithoutRawEventData() throws Exception {
        when(store.require(actor, run)).thenReturn(state("completed"));
        var row = mock(ResultSet.class);
        when(row.getString("tools")).thenReturn("[\"lookup\",\"lookup\"]");
        when(row.getString("skills")).thenReturn("[[\"faq\"],[\"order\",\"lookup\"]]");
        when(row.getString("sources")).thenReturn("[[\"" + source + "\"],[]]");
        var request = new io.cloudweave.governance.UsageData.Batch(actor.project(), java.util.Set.of(run));
        when(usage.totals(request)).thenReturn(new io.cloudweave.governance.UsageData.Totals(java.util.Map.of(
                run, new io.cloudweave.governance.UsageData.Bill(6L, 1L, 32L, null, null, null))));
        when(row.getLong("latency")).thenReturn(227L);
        var fixture = new JdbcTemplate() {
            @Override
            public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
                assertThat(args).containsExactly(false, run, "p", "client", "member", "ev:" + job + ":3");
                assertThat(sql).contains("r.assessment", "r.forgotten_at is null", "r.project=?",
                        "r.client=?", "r.actor=?", "r.idem_key=?", "order by seq").doesNotContain("cw_usage")
                        .doesNotContain("select *", "select kind,data", "r.request", "r.answer");
                try {
                    return List.of(mapper.mapRow(row, 0));
                } catch (SQLException failure) {
                    throw new AssertionError(failure);
                }
            }
        };
        var projection = new RuntimeEvidence(store, fixture, json, usage).capture(actor, job, 3, run, false);
        verify(usage).totals(request);
        assertThat(projection).isEqualTo(new AssessmentEvidence.Summary(List.of("lookup", "lookup"),
                List.of("faq", "order", "lookup"), List.of(source), 227L, 6L, 32L));
        assertThat(json.write(projection)).doesNotContain("private-answer");
    }
}
