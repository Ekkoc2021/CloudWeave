package io.cloudweave.operations;

import io.cloudweave.common.Fault;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

@Repository
class DutyStore {
    record Policy(
            long version,
            boolean enabled,
            String primary,
            String backup,
            int cooldownSeconds,
            int maxReminders,
            int warnSeconds,
            int escalateSeconds,
            int handoverMinutes,
            int mcpSlaMinutes) {
        static Policy defaults() {
            return new Policy(0, false, null, null, 60, 3, 300, 120, 30, 1440);
        }

        void validate() {
            if (version < 0
                    || cooldownSeconds < 5
                    || cooldownSeconds > 3600
                    || maxReminders < 1
                    || maxReminders > 10
                    || warnSeconds > 86400
                    || escalateSeconds < 1
                    || warnSeconds <= escalateSeconds
                    || handoverMinutes < 1
                    || handoverMinutes > 1440
                    || mcpSlaMinutes < 1
                    || mcpSlaMinutes > 10080) throw Fault.invalid("请核对提醒、升级和交接时间，临期提前量须大于升级提前量");
            if ((enabled && (primary == null || backup == null))
                    || primary != null && primary.equals(backup))
                throw Fault.invalid("启用时须设置两位不同的值班人");
        }

        Policy withRoster(String onCall, String alternate) {
            return new Policy(
                    version,
                    enabled && onCall != null,
                    onCall,
                    alternate,
                    cooldownSeconds,
                    maxReminders,
                    warnSeconds,
                    escalateSeconds,
                    handoverMinutes,
                    mcpSlaMinutes);
        }
    }

    record Offer(UUID id, String target, Instant until, String reason, String by) {}

    record Roster(Policy policy, Offer offer) {}

    private final JdbcTemplate db;

    DutyStore(JdbcTemplate db) {
        this.db = db;
    }

    Roster load(String project, boolean lock) {
        return db
                .query(
                        "select * from cw_duty_policy where project=?"
                                + (lock ? " for update" : ""),
                        (r, n) ->
                                new Roster(
                                        new Policy(
                                                r.getLong("version"),
                                                r.getBoolean("enabled"),
                                                r.getString("primary_user"),
                                                r.getString("backup_user"),
                                                r.getInt("cooldown_seconds"),
                                                r.getInt("max_reminders"),
                                                r.getInt("warn_seconds"),
                                                r.getInt("escalate_seconds"),
                                                r.getInt("handover_minutes"),
                                                r.getInt("mcp_sla_minutes")),
                                        r.getString("pending_user") == null
                                                ? null
                                                : new Offer(
                                                        r.getObject("handover_id", UUID.class),
                                                        r.getString("pending_user"),
                                                        r.getTimestamp("pending_until").toInstant(),
                                                        r.getString("pending_reason"),
                                                        r.getString("pending_by"))),
                        project)
                .stream()
                .findFirst()
                .orElse(new Roster(Policy.defaults(), null));
    }

    Instant now() {
        return db.queryForObject("select clock_timestamp()", Timestamp.class).toInstant();
    }

    void save(String project, Policy p, Offer offer, String who, String action, String reason) {
        int changed;
        if (p.version() == 0) {
            changed =
                    db.update(
                            """
insert into cw_duty_policy(project,enabled,primary_user,backup_user,cooldown_seconds,
max_reminders,warn_seconds,escalate_seconds,handover_minutes,mcp_sla_minutes)
values(?,?,?,?,?,?,?,?,?,?) on conflict do nothing
""",
                            project,
                            p.enabled(),
                            p.primary(),
                            p.backup(),
                            p.cooldownSeconds(),
                            p.maxReminders(),
                            p.warnSeconds(),
                            p.escalateSeconds(),
                            p.handoverMinutes(),
                            p.mcpSlaMinutes());
        } else {
            changed =
                    db.update(
                            """
update cw_duty_policy set version=version+1,enabled=?,primary_user=?,backup_user=?,
cooldown_seconds=?,max_reminders=?,warn_seconds=?,escalate_seconds=?,handover_minutes=?,
mcp_sla_minutes=?,pending_user=?,pending_until=?,pending_reason=?,pending_by=?,handover_id=?
where project=? and version=?
""",
                            p.enabled(),
                            p.primary(),
                            p.backup(),
                            p.cooldownSeconds(),
                            p.maxReminders(),
                            p.warnSeconds(),
                            p.escalateSeconds(),
                            p.handoverMinutes(),
                            p.mcpSlaMinutes(),
                            offer == null ? null : offer.target(),
                            offer == null ? null : Timestamp.from(offer.until()),
                            offer == null ? null : offer.reason(),
                            offer == null ? null : offer.by(),
                            offer == null ? null : offer.id(),
                            project,
                            p.version());
        }
        if (changed != 1) throw Fault.conflict("值班表已变化，请刷新重试");
        db.update(
                """
insert into cw_duty_log(project,actor,action,version,primary_user,backup_user,reason)
values(?,?,?,?,?,?,?)
""",
                project,
                who,
                action.equals("RETIME") ? "CONFIGURE" : action,
                p.version() + 1,
                p.primary(),
                p.backup(),
                reason);
        if (p.enabled() && action.equals("RETIME")) {
            db.update(
                    "update cw_inbox_task set next_at=clock_timestamp() where project=? and"
                            + " state='PENDING' and not expired",
                    project);
        }
        if (p.enabled() && Set.of("CONFIGURE", "ACCEPT", "OFFBOARD").contains(action)) {
            db.update(
                    """
update cw_inbox_task set next_at=clock_timestamp(),notified=false,warned=false,escalated=false
where project=? and state='PENDING' and not expired
""",
                    project);
        }
    }

    List<Map<String, Object>> history(String project) {
        return db.queryForList(
                """
select actor,action,version,primary_user as "primary",backup_user as backup,reason,created_at as "createdAt"
from cw_duty_log where project=? order by version desc limit 30
""",
                project);
    }
}
