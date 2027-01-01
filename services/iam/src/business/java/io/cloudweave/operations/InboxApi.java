package io.cloudweave.operations;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.operations.DutyStore.Policy;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

@RestController
class InboxApi {
    record Item(
            String ref,
            String type,
            String title,
            String requester,
            boolean actionable,
            boolean mine,
            String state,
            Instant createdAt,
            Instant deadline,
            boolean escalated,
            int reminders,
            Instant nextReminderAt,
            boolean canRemind) {}

    record Inbox(
            List<Item> items,
            DutyService.View duty,
            List<LocalDutyDirectory.Candidate> candidates,
            boolean canConfigure,
            Instant now,
            boolean truncated) {}

    record Reminder(@NotBlank @Size(max = 80) String ref) {}

    private static final Map<String, Boolean> OK = Map.of("ok", true);
    private final Identities identities;
    private final TaskNotices notices;
    private final DutyStore policies;
    private final DutyService duty;
    private final InboxStore tasks;
    private final Audit audit;
    private final InboxProjection projection;
    private final TransactionTemplate snapshot;
    private final TransactionTemplate commands;

    InboxApi(
            Identities identities,
            TaskNotices notices,
            DutyStore policies,
            DutyService duty,
            InboxStore tasks,
            Audit audit,
            InboxProjection projection,
            PlatformTransactionManager manager) {
        this.projection = projection;
        this.snapshot = new TransactionTemplate(manager);
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionTemplate.ISOLATION_REPEATABLE_READ);
        this.commands = new TransactionTemplate(manager);
        this.identities = identities;
        this.notices = notices;
        this.policies = policies;
        this.duty = duty;
        this.tasks = tasks;
        this.audit = audit;
    }

    private void check(Actor a) {
        if (a.channel() == MemberProfile.Channel.DELEGATED) throw Fault.forbidden();
        identities.fresh(a);
    }

    @GetMapping("/v1/inbox")
    public Inbox list(@Caller Actor a) {
        projection.refresh();
        return snapshot.execute(status -> visible(a));
    }

    private Inbox visible(Actor a) {
        check(a);
        var roster = policies.load(a.project(), false);
        var p = roster.policy();
        var now = policies.now();
        var panel = duty.panel(a, roster, now);
        var reviews = notices.reviews(a);
        var rows = tasks.visible(a, p.mcpSlaMinutes(), reviews);
        List<Item> result = new ArrayList<>();
        for (var t : rows) {
            boolean mine = t.own(a);
            boolean reviewer =
                    t.pending()
                            && !t.requester().equals(a.user())
                            && (reviews.contains(t.ref())
                                    || t.type().equals("MCP")
                                            && a.role() == MemberProfile.Role.OWNER);
            if (!mine && !reviewer) continue;
            result.add(
                    new Item(
                            t.ref(),
                            t.type(),
                            t.title(),
                            t.requester(),
                            reviewer,
                            mine,
                            t.state(),
                            t.opened(),
                            t.deadline(),
                            t.escalated(),
                            t.reminders(),
                            t.retryAt(p),
                            mine
                                    && a.role() != MemberProfile.Role.REVIEWER
                                    && t.canRemind(p, now)));
        }
        return new Inbox(
                result.stream().limit(500).toList(),
                panel.duty(),
                panel.candidates(),
                panel.canConfigure(),
                now,
                rows.size() > 500);
    }

    @PostMapping("/v1/inbox/remind")
    public Object remind(@Caller Actor a, @RequestBody @Valid Reminder input) {
        projection.refresh();
        return commands.execute(status -> remindOwner(a, input));
    }

    private Object remindOwner(Actor a, Reminder input) {
        var p = policies.load(a.project(), true).policy();
        check(a);
        var task = tasks.lock(a.project(), input.ref(), p.mcpSlaMinutes());
        if (!task.own(a)) throw Fault.missing();
        notices.remind(task, p, policies.now());
        audit.record(a, "inbox.remind", input.ref());
        return OK;
    }

    @GetMapping("/admin/inbox/policy")
    Policy policy(@Caller Actor a) {
        a.own();
        check(a);
        return policies.load(a.project(), false).policy();
    }

    @GetMapping("/admin/inbox/history")
    Object history(@Caller Actor a) {
        a.own();
        check(a);
        return policies.history(a.project());
    }

    @PutMapping("/admin/inbox/policy")
    Policy save(@Caller Actor a, @RequestBody Policy policy) {
        return duty.configure(a, policy);
    }

    @PostMapping("/v1/inbox/handover")
    Object handover(@Caller Actor a, @Valid @RequestBody DutyService.Change change) {
        check(a);
        duty.handover(a, change);
        return OK;
    }
}
