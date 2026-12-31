package io.cloudweave.operations;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.MemberProfile;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.*;
import java.time.Instant;
import java.util.*;

@Repository
class InboxStore {
    record Task(
            String project,
            String ref,
            UUID cycle,
            String requester,
            String client,
            String title,
            Instant opened,
            Instant deadline,
            String state,
            boolean notified,
            boolean warned,
            boolean escalated,
            boolean expired,
            int reminders,
            Instant lastReminder) {
        String type() {
            return ref.substring(0, ref.indexOf(':'));
        }

        UUID id() {
            return UUID.fromString(ref.substring(ref.indexOf(':') + 1));
        }

        boolean pending() {
            return "PENDING".equals(state);
        }

        boolean own(Actor a) {
            return a.role() != MemberProfile.Role.REVIEWER
                    && requester.equals(a.user())
                    && (client == null
                            || client.equals(a.client())
                            || (a.channel() == MemberProfile.Channel.CONSOLE
                                    && client.startsWith("w.")));
        }

        Instant retryAt(DutyStore.Policy p) {
            return lastReminder == null ? null : lastReminder.plusSeconds(p.cooldownSeconds());
        }

        boolean canRemind(DutyStore.Policy p, Instant now) {
            return p.enabled()
                    && pending()
                    && reminders < p.maxReminders()
                    && (lastReminder == null || !retryAt(p).isAfter(now));
        }
    }

    private final JdbcTemplate db;

    InboxStore(JdbcTemplate db) {
        this.db = db;
    }

    // A routing deadline for MCP never overrides the authority of the registration service.
    private static final String SELECT =
            """
            select t.*,coalesce(t.due_at,t.opened_at+? * interval '1 minute') deadline,
            case when t.deployment is not null and t.state in ('PENDING','APPROVED')
                     and t.deployment is distinct from a.deployment_version then 'INVALIDATED'
                 when (t.state='PENDING' or (t.state='APPROVED' and t.deployment is not null))
                     and t.due_at<=statement_timestamp() then 'EXPIRED'
                 else t.state end effective
            from cw_inbox_task t left join cw_agent a
                on t.deployment is not null and a.project=t.project and a.agent_key=t.title
            where t.project=?
            """;

    private Task read(ResultSet r, int n) throws SQLException {
        var last = r.getTimestamp("last_reminder");
        return new Task(
                r.getString("project"),
                r.getString("ref"),
                r.getObject("cycle", UUID.class),
                r.getString("requester"),
                r.getString("client"),
                r.getString("title"),
                r.getTimestamp("opened_at").toInstant(),
                r.getTimestamp("deadline").toInstant(),
                r.getString("effective"),
                r.getBoolean("notified"),
                r.getBoolean("warned"),
                r.getBoolean("escalated"),
                r.getBoolean("expired"),
                r.getInt("reminders"),
                last == null ? null : last.toInstant());
    }

    List<Task> visible(Actor actor, int sla, Set<String> reviews) {
        return db.query(
                SELECT
                        + """
 and (t.ref=any(?) or (? and t.ref like 'MCP:%' and t.state='PENDING' and t.requester<>?)
      or (? and t.requester=? and (t.client is null or t.client=? or (? and t.client like 'w.%'))))
 order by (t.state='PENDING' and (t.due_at is null or t.due_at>statement_timestamp())) desc,
        (case when t.state='PENDING' then t.due_at end) asc nulls last,t.opened_at desc,t.ref
 limit 501
""",
                this::read,
                sla,
                actor.project(),
                reviews.toArray(String[]::new),
                actor.role() == MemberProfile.Role.OWNER,
                actor.user(),
                actor.role() != MemberProfile.Role.REVIEWER,
                actor.user(),
                actor.client(),
                actor.channel() == MemberProfile.Channel.CONSOLE);
    }

    Optional<Task> find(String project, String ref, int sla) {
        return db.query(SELECT + " and t.ref=?", this::read, sla, project, ref).stream()
                .findFirst();
    }

    Task lock(String project, String ref, int sla) {
        return db
                .query(SELECT + " and t.ref=? for update of t", this::read, sla, project, ref)
                .stream()
                .findFirst()
                .orElseThrow(Fault::missing);
    }

    void remind(Task t) {
        db.update(
                """
                update cw_inbox_task set reminders=reminders+1,last_reminder=clock_timestamp()
                 where project=? and ref=?
                """,
                t.project(),
                t.ref());
    }

    List<Task> due(String project, int sla) {
        return db.query(
                SELECT
                        + """
                          and t.next_at<=statement_timestamp() order by t.next_at,t.ref
                          limit 24 for update of t skip locked
                        """,
                this::read,
                sla,
                project);
    }

    void schedule(Task task, boolean warned, boolean escalated, boolean expired, Instant next) {
        db.update(
                """
                update cw_inbox_task set notified=true,warned=?,escalated=?,expired=?,next_at=?
                    where project=? and ref=?
                """,
                warned,
                escalated,
                expired,
                next == null ? null : Timestamp.from(next),
                task.project(),
                task.ref());
    }
}
