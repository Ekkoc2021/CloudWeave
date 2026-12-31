package io.cloudweave.notification;

import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Set;
import java.util.regex.Pattern;

/** The producer joins the business transaction. Network I/O is exclusively a worker concern. */
@Service
public class Notifications {
    private static final Set<String> KINDS =
            Set.of(
                    "NEW",
                    "REMINDER",
                    "DUE_SOON",
                    "ESCALATED",
                    "TIMEOUT_ESCALATED",
                    "EXPIRED",
                    "APPROVED",
                    "REJECTED",
                    "CLOSED",
                    "HANDOVER_REQUEST",
                    "HANDOVER_ACCEPTED",
                    "HANDOVER_CANCELLED",
                    "DUTY_CHANGED",
                    "OFFBOARD",
                    "UNASSIGNED",
                    "SLA_BREACH");
    private static final Pattern REF =
            Pattern.compile(
                    "(?:TOOL|FLOW|DUTY):[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}|MCP:[a-z][a-z0-9._-]{0,63}");
    private static final Pattern DEDUP = Pattern.compile("[a-zA-Z0-9:._-]{1,220}");

    private final JdbcTemplate db;
    private final NotificationSettings settings;

    Notifications(JdbcTemplate db, NotificationSettings settings) {
        this.db = db;
        this.settings = settings;
    }

    static void validate(String kind, String ref, String dedup) {
        if (kind == null
                || !KINDS.contains(kind)
                || ref == null
                || !REF.matcher(ref).matches()
                || dedup == null
                || !DEDUP.matcher(dedup).matches()) throw Fault.invalid("消息仅接受预定义事件、资源引用和去重标识");
    }

    @Transactional
    public void send(String project, String recipient, String kind, String ref, String dedup) {
        Json.key(project);
        Json.key(recipient);
        validate(kind, ref, dedup);
        String route = settings.route(project).map(h -> h.routeId()).orElse(null);
        db.update(
                """
                insert into cw_notification(project,recipient,kind,ref,dedup,state,destination)
                values (?,?,?,?,?,?,?) on conflict (project,recipient,kind,ref,dedup) do nothing
                """,
                project,
                recipient,
                kind,
                ref,
                dedup,
                route == null ? "LOCAL" : "PENDING",
                route);
    }
}
