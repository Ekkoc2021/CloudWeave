package io.cloudweave.operations;

import io.cloudweave.identity.LocalDutyDirectory;
import io.cloudweave.notification.Notifications;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class DutyLifecycle {
    private final JdbcTemplate db;
    private final DutyStore store;
    private final LocalDutyDirectory directory;
    private final Notifications notifications;

    public DutyLifecycle(
            JdbcTemplate db,
            DutyStore store,
            LocalDutyDirectory directory,
            Notifications notifications) {
        this.db = db;
        this.store = store;
        this.directory = directory;
        this.notifications = notifications;
    }

    // The owner who proposed a handover can be outside the duty pair.
    private static final String ASSIGNMENTS =
            """
            from cw_duty_policy where ? in (primary_user,backup_user,pending_user)
                or pending_by=('u.'||?) order by project
            """;

    public List<String> affected(String username) {
        return db.queryForList("select project " + ASSIGNMENTS, String.class, username, username);
    }

    public List<String> revisions(String username) {
        return db.queryForList(
                "select project||':'||version " + ASSIGNMENTS + " for update",
                String.class,
                username,
                username);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void offboard(String username) {
        for (String project : affected(username)) {
            var row = store.load(project, true);
            var p = row.policy();
            boolean primary = username.equals(p.primary());
            boolean backup = username.equals(p.backup());
            boolean pending =
                    row.offer() != null
                            && (username.equals(row.offer().target())
                                    || ("u." + username).equals(row.offer().by()));
            if (!primary && !backup && !pending) continue;
            String next = primary ? p.backup() : p.primary();
            String spare = primary || backup ? null : p.backup();
            if (next != null && directory.lookup(project, next).isEmpty()) next = null;
            store.save(
                    project,
                    p.withRoster(next, spare),
                    null,
                    "system",
                    "OFFBOARD",
                    "离职移交 · " + username);
            if (next != null)
                notice(project, next, "OFFBOARD", java.util.UUID.randomUUID(), p.version() + 1);
        }
    }

    void notice(String project, String user, String kind, java.util.UUID id, long version) {
        directory
                .lookup(project, user)
                .ifPresent(
                        a ->
                                notifications.send(
                                        project,
                                        a.user(),
                                        kind,
                                        "DUTY:" + id,
                                        "DUTY:" + version + ":" + id + ":" + kind));
    }

    void expire(String project) {
        var row = store.load(project, true);
        var offer = row.offer();
        if (offer == null || offer.until().isAfter(store.now())) return;
        var p = row.policy();
        store.save(project, p, null, "system", "TIMEOUT", "超时未接班，原值班人继续处理");
        notice(project, p.primary(), "HANDOVER_CANCELLED", offer.id(), p.version() + 1);
    }
}
