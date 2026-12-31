package io.cloudweave.notification;

import io.cloudweave.common.Audit;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.*;
import io.cloudweave.identity.MemberProfile.Channel;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@RestController
@RequestMapping("/v1/inbox/messages")
class MessageApi {
    record Message(long id, String kind, String ref, Instant createdAt, Instant readAt) {}

    record Page(long unread, List<Message> items, Long nextCursor) {}

    record ReadRange(Long through) {}

    record Updated(int updated) {}

    record Failure(
            long id, String kind, String ref, int attempts, Instant failedAt, String error) {}

    record Deliveries(boolean enabled, long pending, long dead, List<Failure> items) {}

    record Retry(int attempts) {}

    private final JdbcTemplate db;
    private final Identities identities;
    private final NotificationSettings settings;
    private final Audit audit;

    MessageApi(JdbcTemplate db, Identities identities, NotificationSettings settings, Audit audit) {
        this.db = db;
        this.identities = identities;
        this.settings = settings;
        this.audit = audit;
    }

    private static void personal(Actor actor) {
        if (actor.channel() == Channel.DELEGATED) throw Fault.forbidden();
    }

    @GetMapping
    Page list(
            @Caller Actor actor,
            @RequestParam(defaultValue = "false") boolean unreadOnly,
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(required = false) Long before) {
        personal(actor);
        if (limit < 1 || limit > 100 || (before != null && before <= 0))
            throw Fault.invalid("请核对消息分页范围");
        // One PostgreSQL snapshot and round trip for the badge and the page. Inline "owned"
        // so each branch can use its own partial or keyset index. An empty page still has a count.
        String sql =
                """
with owned as not materialized (
    select id,kind,ref,created_at,read_at from cw_notification
    where project=? and recipient=?
), page as (
    select * from owned where id < ? %s
    order by id desc limit ?
)
select c.unread, p.* from (select count(*) unread from owned where read_at is null) c
left join page p on true order by p.id desc
"""
                        .formatted(unreadOnly ? "and read_at is null" : "");
        return db.query(
                sql,
                rs -> {
                    var messages = new ArrayList<Message>(limit);
                    long unread = 0;
                    while (rs.next()) {
                        unread = rs.getLong("unread");
                        Long id = rs.getObject("id", Long.class);
                        if (id == null) break;
                        if (messages.size() == limit)
                            return new Page(unread, messages, messages.getLast().id());
                        var read = rs.getTimestamp("read_at");
                        messages.add(
                                new Message(
                                        id,
                                        rs.getString("kind"),
                                        rs.getString("ref"),
                                        rs.getTimestamp("created_at").toInstant(),
                                        read == null ? null : read.toInstant()));
                    }
                    return new Page(unread, messages, null);
                },
                actor.project(),
                actor.user(),
                before == null ? Long.MAX_VALUE : before,
                limit + 1);
    }

    @PostMapping("/{id}/read")
    @Transactional
    Updated mark(@Caller Actor actor, @PathVariable long id) {
        personal(actor);
        int updated =
                db.update(
                        """
                        update cw_notification set read_at=clock_timestamp()
                        where project=? and recipient=? and id=? and read_at is null
                        """,
                        actor.project(),
                        actor.user(),
                        id);
        if (updated == 0
                && !Boolean.TRUE.equals(
                        db.queryForObject(
                                """
select exists(select 1 from cw_notification where project=? and recipient=? and id=?)
""",
                                Boolean.class,
                                actor.project(),
                                actor.user(),
                                id))) throw Fault.missing();
        return new Updated(updated);
    }

    @PostMapping("/read-all")
    Updated markAll(@Caller Actor actor, @RequestBody(required = false) ReadRange range) {
        personal(actor);
        long through = range == null || range.through() == null ? Long.MAX_VALUE : range.through();
        if (through <= 0) throw Fault.invalid("请选择有效消息范围");
        return new Updated(
                db.update(
                        """
                        update cw_notification set read_at=clock_timestamp()
                        where project=? and recipient=? and read_at is null and id<=?
                        """,
                        actor.project(),
                        actor.user(),
                        through));
    }

    @GetMapping("/deliveries")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Deliveries deliveries(@Caller Actor actor) {
        actor.manage();
        var pending =
                db.queryForObject(
                        """
select count(*) from cw_notification where project=? and state in ('PENDING','SENDING')
""",
                        Long.class,
                        actor.project());
        var dead =
                db.queryForObject(
                        "select count(*) from cw_notification where project=? and state='DEAD'",
                        Long.class,
                        actor.project());
        var items =
                db.query(
                        """
                        select id,kind,ref,attempts,finished_at,last_error from cw_notification
                        where project=? and state='DEAD' order by finished_at desc,id desc limit 50
                        """,
                        (r, n) ->
                                new Failure(
                                        r.getLong("id"),
                                        r.getString("kind"),
                                        r.getString("ref"),
                                        r.getInt("attempts"),
                                        r.getTimestamp("finished_at").toInstant(),
                                        r.getString("last_error")),
                        actor.project());
        return new Deliveries(settings.route(actor.project()).isPresent(), pending, dead, items);
    }

    @PostMapping("/deliveries/{id}/retry")
    @Transactional
    Updated retry(@Caller Actor actor, @PathVariable long id, @RequestBody Retry retry) {
        actor.own();
        identities.fresh(actor);
        var route =
                settings.route(actor.project()).orElseThrow(() -> Fault.conflict("当前项目未启用通知网关"));
        // Preserve event_id across manual redrives. A stale request cannot redrive a subsequent
        // failure.
        int changed =
                db.update(
                        """
update cw_notification set state='PENDING',available_at=clock_timestamp(),cycle_attempts=0,
    finished_at=null,last_error=null
where project=? and id=? and state='DEAD' and attempts=? and destination=?
  and created_at>clock_timestamp()-?*interval '1 day'
""",
                        actor.project(),
                        id,
                        retry.attempts(),
                        route.routeId(),
                        settings.retentionDays());
        if (changed != 1) throw Fault.conflict("消息状态或路由已变化，请刷新后核对");
        audit.record(actor, "notification.retry", Long.toString(id));
        return new Updated(changed);
    }
}
