package io.cloudweave.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@SpringBootTest(
        properties = {
            "cw.worker-enabled=false",
            "cw.model.chat-key=integration-test-only",
            "cw.clients[0].project=retention",
            "cw.clients[0].client=test",
            "cw.clients[0].user=user",
            "cw.clients[0].token=test-placeholder-for-retention-lab-00001",
            "cw.clients[0].admin=true"
        })
@EnabledIfEnvironmentVariable(named = "CW_DB_TEST", matches = "true")
@Transactional
class StudyArchiveTest {
    @Autowired JdbcTemplate db;

    @Test
    void agesOnlyAdvisorySummariesAndSeparatesGrantEpochs() {
        // Temporary relations shadow live tables. Even a local integration run cannot age existing
        // data.
        db.execute(
                "create temporary table cw_eval_study (like public.cw_eval_study including all) on"
                    + " commit drop");
        db.execute(
                "create temporary table cw_eval_month (like public.cw_eval_month including all) on"
                    + " commit drop");
        for (int i = 0; i < 5; i++)
            db.update(
                    """
insert into cw_eval_study(id,project,client,actor,kind,phase,jobs,passed,metrics,created_at)
values(?, 'lab', ?, 'maintainer','QUALITY_CONTROL',52,array[?]::uuid[],?,
        '{"marker": 1}'::jsonb, date_trunc('day',now() at time zone 'UTC') at time zone 'UTC' - make_interval(days=>?))
""",
                    UUID.randomUUID(),
                    i == 2 ? "new" : "old",
                    UUID.randomUUID(),
                    i != 0,
                    i == 3 ? 0 : i == 4 ? 990 : 100);
        var first = StudyArchive.rollup(db, 90, 12, 2);
        assertEquals(1, first.expired());
        assertEquals(3, db.queryForObject("select count(*) from cw_eval_study", Integer.class));
        StudyArchive.rollup(db, 90, 12, 10);
        assertEquals(1, db.queryForObject("select count(*) from cw_eval_study", Integer.class));
        assertEquals(2, db.queryForObject("select count(*) from cw_eval_month", Integer.class));
        assertEquals(
                2,
                db.queryForObject(
                        "select total from cw_eval_month where client='old'", Integer.class));
        assertEquals(
                1,
                db.queryForObject(
                        "select passed from cw_eval_month where client='old'", Integer.class));
        assertEquals(new StudyArchive.Cycle(0, 0), StudyArchive.rollup(db, 90, 12, 10));
    }

    @Test
    void invalidLimitsAreRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new StudyArchive(db, null, null, true, 0, 12, 1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new StudyArchive(db, null, null, true, 90, 0, 1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new StudyArchive(db, null, null, true, 90, 12, 1001));
    }
}
