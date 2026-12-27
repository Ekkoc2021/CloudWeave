package io.cloudweave.governance;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.common.Fault;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.util.UUID;

@SpringBootTest(
        properties = {
            "cw.worker-enabled=false",
            "cw.model.chat-key=integration-test-only",
            "cw.clients[0].project=window",
            "cw.clients[0].client=test",
            "cw.clients[0].user=user",
            "cw.clients[0].token=test-placeholder-for-window-lab-00001",
            "cw.clients[0].admin=true"
        })
@EnabledIfEnvironmentVariable(named = "CW_DB_TEST", matches = "true")
@Transactional
class QuotaWindowsTest {
    @Autowired JdbcTemplate db;
    private final String project = "test-" + UUID.randomUUID();

    private void seed(Timestamp now) {
        db.update(
                """
insert into cw_usage(id,project,origin,model,revision,decision,input_rate,output_rate,
    reserved_input,reserved_output,input_tokens,output_tokens,cost_nano,basis,outcome,lock_us,created_at)
select gen_random_uuid(),?,'TEST','test',1,'ALLOW',0,0,2,3,2,3,0,'RESERVED','PENDING',0,
    ?::timestamptz + i*interval '1 microsecond'
from unnest(array[-60000001,-60000000,-59999999,-59500001,-59500000,-59499999,-1000000,-1,0]) i
""",
                project,
                now);
        db.update(
                """
                insert into cw_admission(id,project,actor,kind,decision,revision,lock_us,created_at)
                select id,project,'owner','RUN','ALLOW',1,0,created_at from cw_usage where project=?
                """,
                project);
    }

    @Test
    void exactExclusiveEdgeCorrectionMoveAndDelete() {
        var now =
                db.queryForObject(
                        "select date_trunc('second',clock_timestamp())+interval '500 milliseconds'",
                        Timestamp.class);
        seed(now);
        var windows = new QuotaWindows(db, QuotaWindows.Mode.VERIFY);
        assertEquals(35, windows.tokens(project, now));
        for (int millis = -1300; millis < 1400; millis += 17) {
            var at = new Timestamp(now.getTime() + millis);
            windows.tokens(project, at);
            Boolean same =
                    db.queryForObject(
                            """
select cw_quota_window(?,'requests',?::timestamptz-interval '60 seconds')=
    (select count(*) from cw_admission where project=? and decision='ALLOW'
        and created_at>?::timestamptz-interval '60 seconds')
""",
                            Boolean.class,
                            project,
                            at,
                            project,
                            at);
            assertEquals(true, same);
        }
        db.update("update cw_usage set output_tokens=1 where project=?", project);
        assertEquals(21, windows.tokens(project, now));
        db.update("update cw_usage set project=? where project=?", project + "-next", project);
        assertEquals(0, windows.tokens(project, now));
        assertEquals(21, windows.tokens(project + "-next", now));
        db.update("delete from cw_usage where project=?", project + "-next");
        assertEquals(0, windows.tokens(project + "-next", now));
        db.update("update cw_admission set decision='DENIED' where project=?", project);
        assertEquals(0, windows.admissions(project).rpm());
        db.update("delete from cw_admission where project=?", project);
        assertEquals(0, windows.admissions(project).rpm());
    }

    @Test
    void verificationFailsClosedAndDirectCanRecover() {
        var now = db.queryForObject("select clock_timestamp()", Timestamp.class);
        seed(now);
        db.update("update cw_quota_second set amount=0 where project=?", project);
        var safe = new QuotaWindows(db, QuotaWindows.Mode.VERIFY);
        assertEquals(
                "WINDOW_MISMATCH", assertThrows(Fault.class, () -> safe.admissions(project)).code);
        assertThrows(Fault.class, () -> safe.tokens(project, now));
        assertEquals(35, new QuotaWindows(db, QuotaWindows.Mode.DIRECT).tokens(project, now));
    }
}
