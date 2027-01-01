package io.cloudweave.production;

import java.util.UUID;
import io.cloudweave.production.RolloutsPort.Stats;
import org.springframework.jdbc.core.JdbcTemplate;

@org.springframework.stereotype.Component
public record RunMetrics(JdbcTemplate db) implements TrialMetrics {
    public Stats stats(UUID trial, UUID release) {
        return db.queryForObject(
                """
select count(*) filter(where status='completed'),count(*) filter(where status='failed'),
count(*) filter(where status in ('queued','running')) from cw_run where trial=? and release_id=?
""",
                (r, n) -> new Stats(r.getLong(1), r.getLong(2), r.getLong(3)),
                trial,
                release);
    }
}
