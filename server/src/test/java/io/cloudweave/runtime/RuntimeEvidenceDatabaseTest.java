package io.cloudweave.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;
import io.cloudweave.identity.Actor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.sql.DriverManager;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Explicit opt-in. Only unqualified session-local tables under pg_temp; rolled back even on error. */
@EnabledIfEnvironmentVariable(named = "CW_EVIDENCE_TEST_PORT", matches = "[1-9][0-9]{3,4}")
class RuntimeEvidenceDatabaseTest {
    private final UUID job = UUID.randomUUID();
    private final UUID run = UUID.randomUUID();
    private final UUID source = UUID.randomUUID();
    private final Actor owner = actor("project", "client", "member");

    private static Actor actor(String project, String client, String member) {
        return new Actor(project, client, member, true, Set.of(), Set.of());
    }

    private void fixture(JdbcTemplate db) {
        db.execute("set local search_path=pg_temp,pg_catalog");
        db.execute("""
                create temp table cw_run (id uuid primary key, project text, client text, actor text,
                    idem_key text, status text, assessment boolean, created_at timestamptz,
                    finished_at timestamptz, forgotten_at timestamptz)
                """);
        db.execute("create temp table cw_event(run_id uuid, seq int, kind text, data jsonb)");
        db.execute("create temp table cw_usage(project text, run_id uuid, input_tokens int, output_tokens int, cost_nano bigint)");
        db.update("""
                insert into cw_run values (?, 'project', 'client', 'member', ?, 'completed', true,
                    now(), now()+ interval '227 milliseconds', null)
                """, run, "ev:" + job + ":3");
        db.update("""
                insert into cw_usage values ('project', ?, 10, 20, 90), ('project', ?, 2, 4, 5),
                    ('unrelated', ?, 500, 200, 10000)
                """, run, run, run);
        db.update("""
                insert into cw_event values
                    (?,4,'studio.tool','{"name":"resolve","args":"private"}'),
                    (?,3,'studio.tool','{"name":"lookup","result":"private"}'),
                    (?,2,'studio.prepare','{"skills":["s1","s2"]}'),
                    (?,1,'studio.evidence',jsonb_build_object('ids', jsonb_build_array(?::uuid))),
                    (?,5,'answer.delta','{"text":"private"}')
                """, run, run, run, run, source, run);
    }

    private void missing(Runnable call) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(Fault.class, fault -> assertThat(fault.status).isEqualTo(404));
    }

    @Test
    void realSqlScopesSignalsAndRejectsMismatchedOwnerJobPositionPurposeAndForgottenRuns() throws Exception {
        String url = "jdbc:postgresql://127.0.0.1:" + System.getenv("CW_EVIDENCE_TEST_PORT")
                + "/postgres?connectTimeout=3&socketTimeout=10";
        try (var connection = DriverManager.getConnection(url, "cw_evidence_test", System.getenv("CW_EVIDENCE_TEST_PASSWORD"))) {
            connection.setAutoCommit(false);
            try {
                var db = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
                fixture(db);
                // Isolate the SQL guard by deliberately allowing every request past RunStore.require.
                var store = mock(RunStore.class);
                when(store.require(any(), any())).thenReturn(new Run(run, null, "agent", UUID.randomUUID(),
                        "completed", Instant.EPOCH, "private", List.of(), null));
                var evidence = new RuntimeEvidence(store, db, new Json(new ObjectMapper()), new io.cloudweave.governance.UsageReports(db));
                var sample = evidence.capture(owner, job, 3, run, false);
                assertThat(sample).isEqualTo(new AssessmentEvidence.Summary(List.of("lookup", "resolve"),
                        List.of("s1", "s2"), List.of(source), 227, 36, 95));
                missing(() -> evidence.capture(owner, UUID.randomUUID(), 3, run, false));
                missing(() -> evidence.capture(owner, job, 4, run, false));
                missing(() -> evidence.capture(owner, job, 3, run, true));
                missing(() -> evidence.capture(owner, job, 3, UUID.randomUUID(), false));
                for (var other : List.of(actor("other", "client", "member"), actor("project", "other", "member"),
                        actor("project", "client", "other"))) {
                    missing(() -> evidence.capture(other, job, 3, run, false));
                }
                db.update("update cw_run set idem_key=?", "ej:" + job + ":3");
                assertThat(evidence.capture(owner, job, 3, run, true))
                        .isEqualTo(new AssessmentEvidence.Summary(List.of(), List.of(), List.of(), 227, 36, 95));
                db.update("update cw_run set assessment=false");
                missing(() -> evidence.capture(owner, job, 3, run, true));
                db.update("update cw_run set assessment=true, status='running'");
                missing(() -> evidence.capture(owner, job, 3, run, true));
                db.update("update cw_run set status='completed', forgotten_at=now()");
                missing(() -> evidence.capture(owner, job, 3, run, true));
            } finally {
                connection.rollback();
            }
        }
    }
}
