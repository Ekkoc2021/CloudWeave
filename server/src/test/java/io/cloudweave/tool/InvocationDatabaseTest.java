package io.cloudweave.tool;

import io.cloudweave.tool.ApprovalPolicy.*;

import static io.cloudweave.tool.Invocation.*;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.catalog.*;
import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.runtime.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;
import java.util.concurrent.*;

@SpringBootTest(
        properties = {
            "cw.worker-enabled=false",
            "cw.model.chat-key=fixture-only",
            "cw.clients[0].project=tickets",
            "cw.clients[0].client=test",
            "cw.clients[0].user=maker",
            "cw.clients[0].token=integration-only-review-client-00001",
            "cw.clients[0].admin=true",
            "cw.clients[1].project=tickets",
            "cw.clients[1].client=test",
            "cw.clients[1].user=checker",
            "cw.clients[1].token=integration-only-review-client-00002",
            "cw.clients[1].admin=true",
            "cw.clients[2].project=tickets",
            "cw.clients[2].client=test",
            "cw.clients[2].user=peer",
            "cw.clients[2].token=integration-only-review-client-00003",
            "cw.clients[2].admin=true",
            "cw.clients[3].project=other-tickets",
            "cw.clients[3].client=test",
            "cw.clients[3].user=peer",
            "cw.clients[3].token=integration-only-review-client-00004",
            "cw.clients[3].admin=true",
            "cw.mcp.tools[0].project=tickets",
            "cw.mcp.tools[0].name=lookup",
            "cw.mcp.tools[0].parameter=ticket",
            "cw.mcp.tools[0].endpoint=https://mcp.example.test/mcp",
            "cw.mcp.tools[0].description=工单查询"
        })
@EnabledIfEnvironmentVariable(named = "CW_DB_TEST", matches = "true")
class InvocationDatabaseTest {
    @Autowired ToolApprovals service;
    @Autowired InvocationFence fence;
    @Autowired Access access;
    @Autowired Identities identities;
    @Autowired Catalog catalog;
    @Autowired ToolCatalog tools;
    @Autowired RunStore runs;
    @Autowired JdbcTemplate db;
    @Autowired Json json;
    private Actor maker, checker, peer, outside;
    private final String agent = "check-" + UUID.randomUUID();
    private final String key = "once-" + UUID.randomUUID();
    private final Run.Input input = new Run.Input("synthetic", null, Map.of("ticket", "WO-21"));
    private final AgentSpec spec =
            new AgentSpec(
                    "work",
                    "",
                    "Read only",
                    AgentSpec.Mode.AGENT,
                    null,
                    1,
                    0,
                    60,
                    List.of("lookup"),
                    "",
                    List.of("ticket"));

    @BeforeEach
    void setup() {
        maker = access.resolve("tickets", "test", "maker");
        checker = access.resolve("tickets", "test", "checker");
        peer = access.resolve("tickets", "test", "peer");
        outside = access.resolve("other-tickets", "test", "peer");
        catalog.save(maker, agent, 0, spec);
        catalog.publish(maker, agent, 1);
    }

    @Test
    void unattendedBatchChecksLaterOptionalBindingsWithoutIssuingTickets() {
        service.requireUnattended(maker, agent, spec, List.of(input.inputs()));
        change(0, Mode.SINGLE);
        service.requireUnattended(maker, agent, spec, List.of(Map.of()));
        assertThatThrownBy(() -> service.requireUnattended(
                        maker, agent, spec, List.of(Map.of(), input.inputs())))
                .isInstanceOfSatisfying(Fault.class, e -> {
                    assertThat(e.code).isEqualTo("TOOL_APPROVAL_UNSUPPORTED");
                    assertThat(e.getMessage()).contains("第 2 题").doesNotContain("WO-21");
                });
        change(1, Mode.DUAL);
        assertThatThrownBy(() -> service.requireUnattended(maker, agent, spec, List.of(input.inputs())))
                .isInstanceOfSatisfying(Fault.class,
                        e -> assertThat(e.code).isEqualTo("TOOL_APPROVAL_UNSUPPORTED"));
        assertThat(db.queryForObject("select count(*) from cw_invocation where agent_key=?",
                Integer.class, agent)).isZero();
        change(2, Mode.DENY);
        assertThatThrownBy(() -> service.requireUnattended(maker, agent, spec, List.of(input.inputs())))
                .isInstanceOfSatisfying(Fault.class, e -> assertThat(e.code).isEqualTo("TOOL_DENIED"));
    }

    private Settings change(long revision, Mode mode) {
        return service.save(
                maker, agent, new Change(revision, 600, List.of(new Rule("lookup", mode))));
    }

    private Receipt approve(Actor actor, Receipt current) {
        return service.decide(
                actor, current.id(), new Decision(current.version(), Action.APPROVE, "授权对象已复核"));
    }

    @Test
    void dualReviewRequiresDistinctUsersAndTheExactRunAndArguments() {
        change(0, Mode.DUAL);
        assertThatThrownBy(() -> runs.create(maker, agent, key, input))
                .isInstanceOfSatisfying(
                        Fault.class, e -> assertThat(e.code).isEqualTo("TOOL_APPROVAL_REQUIRED"));
        var t = service.request(maker, agent, key, input);
        assertThat(service.request(maker, agent, key, input).id()).isEqualTo(t.id());
        assertThat(service.queue(maker, false)).extracting(Receipt::id).doesNotContain(t.id());
        assertThat(service.queue(peer, false)).extracting(Receipt::id).contains(t.id());
        assertThatThrownBy(() -> approve(maker, t)).isInstanceOf(Fault.class);
        assertThatThrownBy(() -> approve(outside, t))
                .isInstanceOfSatisfying(Fault.class, e -> assertThat(e.status).isEqualTo(404));
        var one = approve(checker, t);
        assertThat(one.status()).isEqualTo(State.PENDING);
        assertThatThrownBy(() -> approve(checker, one)).isInstanceOf(Fault.class);
        assertThatThrownBy(() -> approve(peer, t)).isInstanceOf(Fault.class);
        assertThat(approve(peer, one).status()).isEqualTo(State.APPROVED);
        var changed = new Run.Input("changed", null, input.inputs());
        assertThatThrownBy(() -> runs.create(maker, agent, key, changed)).isInstanceOf(Fault.class);
        assertThatThrownBy(() -> runs.create(maker, agent, key + "x", input))
                .isInstanceOf(Fault.class);
        var run = runs.create(maker, agent, key, input);
        assertThat(runs.create(maker, agent, key, input).runId()).isEqualTo(run.runId());
        assertThat(service.status(maker, t.id()).status()).isEqualTo(State.USED);
        var target = tools.validate(maker, spec).getFirst();
        var args = json.mapper().createObjectNode().put("ticket", "WO-21");
        db.update("update cw_run set status='running' where id=?", run.runId());
        assertThatThrownBy(
                        () ->
                                fence.beforeSend(
                                        run.runId(),
                                        target,
                                        args.deepCopy().put("ticket", "WO-22"),
                                        () -> {}))
                .isInstanceOf(Fault.class);
        assertThatThrownBy(
                        () ->
                                fence.beforeSend(
                                        run.runId(),
                                        target,
                                        args,
                                        () -> {
                                            throw Fault.forbidden();
                                        }))
                .isInstanceOfSatisfying(Fault.class, e -> assertThat(e.status).isEqualTo(403));
        fence.beforeSend(run.runId(), target, args, () -> {});
        assertThatThrownBy(() -> fence.beforeSend(run.runId(), target, args, () -> {}))
                .isInstanceOf(Fault.class);
        runs.cancel(maker, run.runId());
    }

    @Test
    void policyVersionExpiryAndInternalChannelsFailClosed() {
        assertThat(change(0, Mode.SINGLE).revision()).isEqualTo(1);
        assertThatThrownBy(() -> change(0, Mode.AUTO)).isInstanceOf(Fault.class);
        var t = service.request(maker, agent, key, input);
        db.update(
                "update cw_invocation set expires_at=now()-interval '1 minute' where id=?", t.id());
        assertThat(service.status(maker, t.id()).status()).isEqualTo(State.EXPIRED);
        assertThatThrownBy(() -> approve(peer, t)).isInstanceOf(Fault.class);
        var next = service.request(maker, agent, key + "b", input);
        var approved = approve(checker, next);
        assertThat(approved.status()).isEqualTo(State.APPROVED);
        assertThatThrownBy(
                        () ->
                                runs.evaluate(
                                        maker,
                                        agent,
                                        t.releaseId(),
                                        UUID.randomUUID(),
                                        0,
                                        input,
                                        false))
                .isInstanceOfSatisfying(
                        Fault.class,
                        e -> assertThat(e.code).isEqualTo("TOOL_APPROVAL_UNSUPPORTED"));
        change(1, Mode.DENY);
        assertThat(service.status(maker, next.id()).status()).isEqualTo(State.INVALIDATED);
        assertThatThrownBy(() -> runs.create(maker, agent, key + "b", input))
                .isInstanceOfSatisfying(
                        Fault.class, e -> assertThat(e.code).isEqualTo("TOOL_DENIED"));
    }

    @Test
    void returningToTheOriginalReleaseDoesNotRestoreApprovals() {
        change(0, Mode.SINGLE);
        var pending = service.request(maker, agent, key + "p", input);
        var first = approve(checker, service.request(maker, agent, key, input));
        var admitted = approve(checker, service.request(maker, agent, key + "a", input));
        var run = runs.create(maker, agent, key + "a", input);
        catalog.save(maker, agent, 1, spec);
        catalog.publish(maker, agent, 2, catalog.draft(maker, agent).deploymentVersion(), null);
        catalog.rollback(
                maker, agent, first.releaseId(), catalog.draft(maker, agent).deploymentVersion());
        assertThat(catalog.draft(maker, agent).activeId()).isEqualTo(first.releaseId());
        assertThat(service.status(maker, first.id()).status()).isEqualTo(State.INVALIDATED);
        assertThat(service.queue(peer, false)).extracting(Receipt::id).doesNotContain(pending.id());
        assertThatThrownBy(() -> approve(peer, pending)).isInstanceOf(Fault.class);
        assertThatThrownBy(() -> runs.create(maker, agent, key, input)).isInstanceOf(Fault.class);
        var target = tools.validate(maker, spec).getFirst();
        db.update("update cw_run set status='running' where id=?", run.runId());
        var args = json.mapper().createObjectNode().put("ticket", "WO-21");
        assertThatThrownBy(() -> fence.beforeSend(run.runId(), target, args, () -> {}))
                .isInstanceOf(Fault.class);
        assertThat(
                        db.queryForObject(
                                "select count(*) from cw_invocation_use where id=?",
                                Integer.class,
                                admitted.id()))
                .isZero();
        runs.cancel(maker, run.runId());
    }

    @Test
    void switchingToAutomaticCannotUpgradeAnAlreadyReviewedRun() {
        change(0, Mode.SINGLE);
        var receipt = approve(checker, service.request(maker, agent, key, input));
        var run = runs.create(maker, agent, key, input);
        var target = tools.validate(maker, spec).getFirst();
        var args = json.mapper().createObjectNode().put("ticket", "WO-21");
        db.update("update cw_run set status='running' where id=?", run.runId());
        change(1, Mode.AUTO);
        assertThatThrownBy(() -> fence.beforeSend(run.runId(), target, args, () -> {}))
                .isInstanceOfSatisfying(Fault.class, e -> assertThat(e.status).isEqualTo(409));
        assertThat(
                        db.queryForObject(
                                "select count(*) from cw_invocation_use where id=?",
                                Integer.class,
                                receipt.id()))
                .isZero();
        runs.cancel(maker, run.runId());
        var fresh = runs.create(maker, agent, key + "fresh", input);
        db.update("update cw_run set status='running' where id=?", fresh.runId());
        fence.beforeSend(fresh.runId(), target, args, () -> {});
        runs.cancel(maker, fresh.runId());
    }

    @Test
    void changingReviewersMembershipEpochInvalidatesTheirVote() {
        var scope = UUID.randomUUID();
        String user = "r-" + scope;
        var profile =
                new MemberProfile(
                        MemberProfile.Role.ADMIN,
                        MemberProfile.Channel.ENTERPRISE,
                        true,
                        false,
                        1,
                        "office",
                        user,
                        new Rights(Set.of(agent), Set.of(), Set.of("lookup/WO-21")));
        db.update(
                "insert into cw_member(project,member,version,scope_id,profile)"
                        + " values('tickets',?,1,?,?::jsonb)",
                user,
                scope,
                json.write(profile));
        var admin =
                identities.resolve(
                        "tickets", "m." + scope, user, java.time.Instant.now().plusSeconds(180));
        change(0, Mode.SINGLE);
        var ticket = service.request(maker, agent, key, input);
        assertThat(service.queue(admin, false)).extracting(Receipt::id).contains(ticket.id());
        assertThat(approve(admin, ticket).status()).isEqualTo(State.APPROVED);
        db.update(
                "update cw_member set scope_id=?,version=version+1 where project='tickets' and"
                        + " member=?",
                UUID.randomUUID(),
                user);
        assertThatThrownBy(() -> runs.create(maker, agent, key, input))
                .isInstanceOfSatisfying(Fault.class, e -> assertThat(e.status).isEqualTo(403));
    }

    @Test
    void conflictAllowsOnlyOnePlaceInTheAuditLog() throws Exception {
        change(0, Mode.SINGLE);
        var ticket = service.request(maker, agent, key, input);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var tasks =
                    List.of(peer, checker).stream()
                            .map(
                                    actor ->
                                            pool.submit(
                                                    () -> {
                                                        start.await();
                                                        try {
                                                            approve(actor, ticket);
                                                            return 200;
                                                        } catch (Fault fault) {
                                                            return fault.status;
                                                        }
                                                    }))
                            .toList();
            start.countDown();
            assertThat(
                            List.of(
                                    tasks.getFirst().get(10, TimeUnit.SECONDS),
                                    tasks.getLast().get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
        var item =
                service.queue(maker, true).stream()
                        .filter(r -> r.id().equals(ticket.id()))
                        .findFirst()
                        .orElseThrow();
        assertThat(item.decisions()).hasSize(1);
        assertThat(item.status()).isEqualTo(State.APPROVED);
    }
}
