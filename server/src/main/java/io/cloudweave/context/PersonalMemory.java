package io.cloudweave.context;

import io.cloudweave.catalog.Catalog;
import io.cloudweave.common.*;
import io.cloudweave.governance.ProjectRules;
import io.cloudweave.identity.*;
import io.cloudweave.production.Guard;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

/** A person can confirm only their own complete input. Contents stay in the originating run. */
@Service
public class PersonalMemory {
    public enum Kind {
        PREFERENCE,
        EPISODE
    }

    public record Pin(
            @NotNull UUID sourceRun,
            @NotNull Kind kind,
            @NotBlank @Size(max = 512) String question,
            UUID expectedId,
            @PositiveOrZero long expectedRevision,
            @AssertTrue boolean confirm) {}

    public record Entry(
            UUID id,
            String slot,
            Kind kind,
            long revision,
            UUID sourceRun,
            UUID conversation,
            String question,
            Instant expiresAt,
            Instant reviewAt,
            boolean reviewRequired) {}

    public enum Decision {
        PAUSE,
        CONFIRM
    }

    public record Review(
            @NotNull UUID id,
            @Positive long expectedRevision,
            @NotNull Decision decision,
            @Size(max = 512) String question) {}

    record Page(boolean enabled, int capacity, boolean preferences, List<Entry> entries) {}

    private final JdbcTemplate db;
    private final Identities identities;
    private final Catalog catalog;
    private final MemoryPlans plans;
    private final ProjectRules rules;
    private final Audit audit;
    private final Guard guard;
    private final PersonalEntries records;

    PersonalMemory(
            PersonalEntries records,
            JdbcTemplate db,
            Identities identities,
            Catalog catalog,
            MemoryPlans plans,
            ProjectRules rules,
            Audit audit,
            Guard guard) {
        this.db = db;
        this.identities = identities;
        this.catalog = catalog;
        this.plans = plans;
        this.rules = rules;
        this.audit = audit;
        this.guard = guard;
        this.records = records;
    }

    static boolean eligible(Actor a) {
        return a.channel() == MemberProfile.Channel.KEY
                || a.channel() == MemberProfile.Channel.ENTERPRISE;
    }

    private void authorize(Actor a) {
        if (!eligible(a)) throw Fault.forbidden();
        identities.fresh(a);
    }

    Page list(Actor a, String agent) {
        authorize(a);
        var release = catalog.version(a, Json.key(agent), null);
        var plan = plans.resolve(a, release.spec());
        if (plan == null || plan.personal() == null) return new Page(false, 0, false, List.of());
        return new Page(
                true,
                plan.personal().capacity(),
                plan.personal().preferences(),
                records.entries(a, agent, release.id()));
    }

    @Transactional
    public Entry pin(Actor a, String agent, String slot, Pin change) {
        authorize(a);
        Json.key(slot);
        rules.lock(a.project());
        identities.fresh(a);
        var release = catalog.version(a, Json.key(agent), null);
        var profile = plans.resolve(a, release.spec());
        if (profile == null || profile.personal() == null) throw Fault.forbidden();
        var policy = profile.personal();
        if (!change.confirm || change.kind == Kind.PREFERENCE && !policy.preferences())
            throw Fault.invalid("请确认内容及模板允许的类型");
        if (!MemoryGuard.eligible(change.question)) throw Fault.invalid("内容未通过记忆检查");
        guard.check(a, change.question, null);
        var expiry =
                db
                        .queryForList(
                                """
                                select created_at+? * interval '1 day' from cw_run where id=? and
                                """
                                        + PersonalEntries.SCOPE
                                        + """
and flow_id is null and status='completed' and forgotten_at is null and memory_eligible is not false
and request->>'message'=? and created_at>statement_timestamp()-?*interval '1 day'
and cw_live_sources(project,citations) and cw_live_sources(project,context_sources) for share
""",
                                java.sql.Timestamp.class,
                                policy.days(),
                                change.sourceRun,
                                a.project(),
                                a.client(),
                                a.user(),
                                agent,
                                release.id(),
                                change.question,
                                policy.days())
                        .stream()
                        .findFirst()
                        .orElseThrow(Fault::missing);
        db.update(
                "update cw_personal_memory set removed_at=now() where "
                        + PersonalEntries.SCOPE
                        + " and removed_at is null and expires_at<=statement_timestamp()",
                a.project(),
                a.client(),
                a.user(),
                agent,
                release.id());
        var all = records.entries(a, agent, release.id());
        if (change.kind() == Kind.PREFERENCE
                && Boolean.TRUE.equals(policy.singlePreference())
                && all.stream()
                        .anyMatch(e -> e.kind() == Kind.PREFERENCE && !e.slot().equals(slot)))
            throw Fault.conflict("模板只允许一个偏好槽位，请核对并更正原槽位");
        var old = all.stream().filter(e -> e.slot.equals(slot)).findFirst();
        if (!Objects.equals(old.map(Entry::id).orElse(null), change.expectedId)
                || old.map(Entry::revision).orElse(0L) != change.expectedRevision)
            throw Fault.conflict("记忆版本已变化");
        if (old.isEmpty() && all.size() >= policy.capacity())
            throw Fault.conflict("个人记忆已满，请先移除无效条目");
        if (old.isPresent() && old.get().sourceRun.equals(change.sourceRun))
            throw Fault.conflict("同一条输入已保存");
        // Retire the old reference so old answers and every descendant fail the same read check.
        if (old.isPresent()) retire(a, old.get().id, change.expectedRevision);
        UUID id = UUID.randomUUID();
        db.update(
                """
insert into cw_personal_memory(id,project,client,actor,agent_key,release_id,slot,kind,revision,source_run,expires_at,review_at)
values(?,?,?,?,?,?,?,?,?,?,?,statement_timestamp()+?::int*interval '1 day')
""",
                id,
                a.project(),
                a.client(),
                a.user(),
                agent,
                release.id(),
                slot,
                change.kind.name(),
                change.expectedRevision + 1,
                change.sourceRun,
                expiry,
                policy.reviewDays());
        audit.record(a, "memory.confirmed", id.toString());
        return records.entries(a, agent, release.id()).stream()
                .filter(e -> e.id.equals(id))
                .findFirst()
                .orElseThrow(Fault::missing);
    }

    @Transactional
    public Entry review(Actor a, String agent, String slot, Review request) {
        authorize(a);
        Json.key(slot);
        rules.lock(a.project());
        identities.fresh(a);
        var release = catalog.version(a, Json.key(agent), null);
        var profile = plans.resolve(a, release.spec());
        if (profile == null || profile.personal() == null) throw Fault.forbidden();
        var entry =
                records.entries(a, agent, release.id()).stream()
                        .filter(row -> row.slot().equals(slot) && row.id().equals(request.id()))
                        .findFirst()
                        .orElseThrow(Fault::missing);
        boolean confirm = request.decision() == Decision.CONFIRM;
        if (entry.revision() != request.expectedRevision() || entry.reviewRequired() != confirm)
            throw Fault.conflict("状态或修订号已变化，请重新读取");
        if (confirm) {
            if (entry.question() == null
                    || !entry.question().equals(request.question())
                    || !MemoryGuard.eligible(entry.question())) throw Fault.invalid("请重新核对可见的原话");
            guard.check(a, entry.question(), null);
        }
        // A revision change prevents an expired response from becoming readable again.
        if (!records.review(
                a, agent, release.id(), entry, confirm, profile.personal().reviewDays()))
            throw Fault.conflict("条目已过期或来源已变化");
        audit.record(a, confirm ? "memory.reviewed" : "memory.paused", entry.id().toString());
        return records.entries(a, agent, release.id()).stream()
                .filter(row -> row.id().equals(entry.id()))
                .findFirst()
                .orElseThrow(Fault::missing);
    }

    /**
     * Isolate the original statement, not just one alias of it. Dependent answers fail
     * cw_live_sources.
     */
    @Transactional
    public void quarantine(Actor a, String agent, String slot, UUID id, long revision) {
        authorize(a);
        rules.lock(a.project());
        identities.fresh(a);
        var release = catalog.version(a, Json.key(agent), null);
        var entry =
                records.entries(a, agent, release.id()).stream()
                        .filter(
                                e ->
                                        e.slot().equals(slot)
                                                && e.id().equals(id)
                                                && e.revision() == revision)
                        .findFirst()
                        .orElseThrow(Fault::missing);
        int changed =
                db.update(
                        "update cw_run set memory_eligible=false,learning_path=null where id=? and "
                                + PersonalEntries.SCOPE
                                + " and forgotten_at is null and memory_eligible is not false",
                        entry.sourceRun(),
                        a.project(),
                        a.client(),
                        a.user(),
                        agent,
                        release.id());
        if (changed != 1) throw Fault.conflict("记忆已失效");
        db.update(
                "update cw_personal_memory set removed_at=clock_timestamp() where source_run=? and "
                        + PersonalEntries.SCOPE
                        + " and removed_at is null",
                entry.sourceRun(),
                a.project(),
                a.client(),
                a.user(),
                agent,
                release.id());
        audit.record(a, "memory.quarantined", id.toString());
    }

    @Transactional
    public void remove(Actor a, UUID id, long revision) {
        authorize(a);
        rules.lock(a.project());
        identities.fresh(a);
        retire(a, id, revision);
    }

    private void retire(Actor a, UUID id, long revision) {
        int changed =
                db.update(
                        """
update cw_personal_memory set removed_at=clock_timestamp()
where project=? and client=? and actor=? and id=? and revision=? and removed_at is null
""",
                        a.project(),
                        a.client(),
                        a.user(),
                        id,
                        revision);
        if (changed != 1) throw Fault.missing();
        audit.record(a, "memory.removed", id.toString());
    }
}

@RestController
record PersonalMemoryApi(PersonalMemory personal) {
    @GetMapping("/v1/agents/{agent}/memories")
    PersonalMemory.Page list(@Caller Actor a, @PathVariable String agent) {
        return personal.list(a, agent);
    }

    @PutMapping("/v1/agents/{agent}/memories/{slot}")
    PersonalMemory.Entry pin(
            @Caller Actor a,
            @PathVariable String agent,
            @PathVariable String slot,
            @Valid @RequestBody PersonalMemory.Pin change) {
        return personal.pin(a, agent, slot, change);
    }

    @PostMapping("/v1/agents/{agent}/memories/{slot}/review")
    PersonalMemory.Entry review(
            @Caller Actor a,
            @PathVariable String agent,
            @PathVariable String slot,
            @Valid @RequestBody PersonalMemory.Review request) {
        return personal.review(a, agent, slot, request);
    }

    record Quarantine(@NotNull UUID id, @Positive long expectedRevision) {}

    @PostMapping("/v1/agents/{agent}/memories/{slot}/quarantine")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    void quarantine(
            @Caller Actor a,
            @PathVariable String agent,
            @PathVariable String slot,
            @Valid @RequestBody Quarantine request) {
        personal.quarantine(a, agent, slot, request.id(), request.expectedRevision());
    }

    @DeleteMapping("/v1/memories/{id}")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    void remove(@Caller Actor a, @PathVariable UUID id, @RequestParam long revision) {
        personal.remove(a, id, revision);
    }
}
