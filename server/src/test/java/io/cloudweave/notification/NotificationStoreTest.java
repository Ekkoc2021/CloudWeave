package io.cloudweave.notification;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import io.cloudweave.common.Fault;
import io.cloudweave.notification.NotificationGateway.Outcome;
import io.cloudweave.production.Drain;
import io.micrometer.core.instrument.MeterRegistry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/** Real PostgreSQL, rolled back automatically. No worker or live notification provider. */
@SpringBootTest(
        properties = {
            "cw.worker-enabled=false",
            "cw.model.chat-key=integration-test-only",
            "cw.clients[0].project=notify-a",
            "cw.clients[0].client=desktop",
            "cw.clients[0].user=manager",
            "cw.clients[0].token=fixture-notify-private-owner-000001",
            "cw.clients[0].admin=true",
            "cw.clients[1].project=notify-a",
            "cw.clients[1].client=portal",
            "cw.clients[1].user=staff",
            "cw.clients[1].token=fixture-notify-private-staff-000002",
            "cw.clients[1].admin=false",
            "cw.notifications.enabled=true",
            "cw.notifications.allow-loopback=true",
            "cw.notifications.max-attempts=2",
            "cw.notifications.webhooks[0].project=notify-a",
            "cw.notifications.webhooks[0].url=http://127.0.0.1:9/notifications",
            "cw.notifications.webhooks[0].secret=fixture-notify-loopback-only-00001"
        })
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "CW_DB_TEST", matches = "true")
@Transactional
class NotificationStoreTest {
    private static final String PROJECT = "notify-a";
    private static final String OWNER = "Bearer fixture-notify-private-owner-000001";
    private static final String STAFF = "Bearer fixture-notify-private-staff-000002";
    private static final String MESSAGES = "/v1/inbox/messages";
    private static final String DELIVERY = MESSAGES + "/deliveries";
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired Notifications notifications;
    @Autowired NotificationOutbox outbox;
    @Autowired RecipientGate gate;
    @Autowired NotificationSettings settings;
    @Autowired NotificationGateway gateway;
    @Autowired Drain drain;
    @Autowired MeterRegistry meter;
    @Autowired DeliveryPolicy livePolicy;

    @Test
    void actualPolicyDropsObsoleteShiftTaskAndHandover() {
        var offer = UUID.randomUUID();
        var cycle = UUID.randomUUID();
        for (String user : List.of("day-team", "night-team")) {
            db.update(
                    "insert into cw_account(username,display_name,password_hash) values (?,?,?)",
                    user,
                    user,
                    "unusable");
            db.update(
                    """
insert into cw_space_grant(project,username,role_key,enabled) values (?,?,'OWNER',true)
""",
                    PROJECT,
                    user);
        }
        db.update(
                """
insert into cw_duty_policy(project,enabled,primary_user,backup_user,cooldown_seconds,
    max_reminders,warn_seconds,escalate_seconds,handover_minutes,mcp_sla_minutes,
    pending_user,pending_until,pending_reason,pending_by,handover_id)
values (?,true,'day-team','night-team',30,3,120,60,30,60,
    'night-team',now()+interval '20 minutes','lab','u.day-team',?)
""",
                PROJECT,
                offer);
        db.update(
                """
                insert into cw_inbox_task(project,ref,cycle,requester,title,opened_at,state)
                values (?,'MCP:desk',?,'staff','desk',now(),'PENDING')
                """,
                PROJECT,
                cycle);
        String dedup = cycle + ":1:0";
        assertTrue(livePolicy.current(PROJECT, "u.day-team", "NEW", "MCP:desk", dedup));
        assertFalse(
                livePolicy.current(
                        PROJECT, "u.day-team", "NEW", "MCP:desk", UUID.randomUUID() + ":1:0"));
        assertTrue(
                livePolicy.current(
                        PROJECT, "u.night-team", "HANDOVER_REQUEST", "DUTY:" + offer, "offer"));
        db.update(
                """
update cw_duty_policy set primary_user='night-team',backup_user='day-team',
    version=version+1,pending_user=null,pending_until=null,handover_id=null where project=?
""",
                PROJECT);
        assertFalse(
                livePolicy.current(
                        PROJECT, "u.night-team", "HANDOVER_REQUEST", "DUTY:" + offer, "offer"));
        assertFalse(livePolicy.current(PROJECT, "u.day-team", "NEW", "MCP:desk", dedup));
        assertTrue(livePolicy.current(PROJECT, "u.night-team", "NEW", "MCP:desk", cycle + ":2:0"));
        db.update(
                "update cw_inbox_task set state='APPROVED' where project=? and ref='MCP:desk'",
                PROJECT);
        assertFalse(livePolicy.current(PROJECT, "u.night-team", "NEW", "MCP:desk", cycle + ":2:0"));
        assertTrue(
                livePolicy.current(PROJECT, "staff", "APPROVED", "MCP:desk", cycle + ":APPROVED"));
    }

    private NotificationOutbox withPolicy(DeliveryPolicy policy) {
        var factory = new DefaultListableBeanFactory();
        factory.registerSingleton("policy", policy);
        return new NotificationOutbox(
                db,
                settings,
                gateway,
                gate,
                factory.getBeanProvider(DeliveryPolicy.class),
                drain,
                meter,
                false);
    }

    @Test
    void revalidateStaleOrTemporarilyUnavailablePolicyBeforeRetry() {
        long id = send(PROJECT, "staff", "sensitive");
        var first = outbox.claim();
        assertEquals(id, first.id());
        assertEquals(64, first.destination().length());
        assertFalse(first.destination().contains("127.0.0.1"));
        var unavailable =
                withPolicy(
                        (project, recipient, kind, ref, dedup) -> {
                            throw new Fault(503, "TEMPORARY", "synthetic");
                        });
        var failed = unavailable.dispatch(first);
        assertEquals(Outcome.UNAVAILABLE, failed);
        assertTrue(unavailable.finish(first, failed));
        db.update(
                "update cw_notification set available_at=now()-interval '1 second' where id=?", id);
        var next = outbox.claim();
        var obsolete =
                withPolicy(
                        (project, recipient, kind, ref, dedup) -> {
                            assertEquals("sensitive", dedup);
                            assertEquals("staff", recipient);
                            assertEquals("MCP:desk", ref);
                            return false;
                        });
        assertEquals(Outcome.OBSOLETE, obsolete.dispatch(next));
        assertTrue(obsolete.finish(next, Outcome.OBSOLETE));
        assertEquals(
                "SKIPPED",
                db.queryForObject(
                        "select state from cw_notification where id=?", String.class, id));
        assertNull(outbox.claim());
    }

    private long send(String project, String user, String dedup) {
        notifications.send(project, user, "NEW", "MCP:desk", dedup);
        return db.queryForObject(
                """
                select id from cw_notification
                    where project=? and recipient=? and dedup=? and kind='NEW' and ref='MCP:desk'
                """,
                Long.class,
                project,
                user,
                dedup);
    }

    @Test
    void isolationDeduplicationAndStablePaging() throws Exception {
        long oldest = send(PROJECT, "staff", "first");
        assertEquals(oldest, send(PROJECT, "staff", "first"));
        long middle = send(PROJECT, "staff", "second");
        long foreign = send("notify-b", "staff", "first");
        long peer = send(PROJECT, "manager", "first");
        assertEquals(
                "LOCAL",
                db.queryForObject(
                        "select state from cw_notification where id=?", String.class, foreign));

        mvc.perform(get(MESSAGES).param("limit", "1").header("Authorization", STAFF))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.unread").value(2))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.nextCursor").value(middle))
                .andExpect(jsonPath("$.items[0].destination").doesNotExist())
                .andExpect(jsonPath("$.items[0].dedup").doesNotExist());
        send(PROJECT, "staff", "after-list");
        mvc.perform(
                        get(MESSAGES)
                                .param("before", Long.toString(oldest))
                                .param("unreadOnly", "true")
                                .header("Authorization", STAFF))
                .andExpect(jsonPath("$.items.length()").value(0))
                .andExpect(jsonPath("$.unread").value(3))
                .andExpect(jsonPath("$.nextCursor").isEmpty());
        mvc.perform(
                        get(MESSAGES)
                                .param("before", Long.toString(middle))
                                .header("Authorization", STAFF))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(oldest));
        for (long hidden : List.of(foreign, peer))
            mvc.perform(post(MESSAGES + "/" + hidden + "/read").header("Authorization", STAFF))
                    .andExpect(status().isNotFound());
        for (int changed : List.of(1, 0))
            mvc.perform(post(MESSAGES + "/" + oldest + "/read").header("Authorization", STAFF))
                    .andExpect(jsonPath("$.updated").value(changed));
        mvc.perform(
                        post(MESSAGES + "/read-all")
                                .header("Authorization", STAFF)
                                .contentType("application/json")
                                .content("{\"through\":" + middle + "}"))
                .andExpect(jsonPath("$.updated").value(1));
        mvc.perform(get(MESSAGES).param("unreadOnly", "true").header("Authorization", STAFF))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.unread").value(1));
        mvc.perform(get(MESSAGES).param("limit", "101").header("Authorization", STAFF))
                .andExpect(status().isBadRequest());
        mvc.perform(get(DELIVERY).header("Authorization", STAFF)).andExpect(status().isForbidden());
    }

    @Test
    void expiredLeaseCannotFinalizeAfterAnotherReplicaOrOwnerRetry() throws Exception {
        long id = send(PROJECT, "staff", "lease");
        var first = outbox.claim();
        assertEquals(id, first.id());
        assertNull(outbox.claim());
        db.update(
                "update cw_notification set available_at=now()-interval '1 minute' where id=?", id);
        var second = outbox.claim();
        assertEquals(first.event().eventId(), second.event().eventId());
        assertFalse(outbox.finish(first, Outcome.DELIVERED));
        assertTrue(outbox.finish(second, Outcome.TIMEOUT));
        mvc.perform(get(DELIVERY).header("Authorization", OWNER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dead").value(1))
                .andExpect(jsonPath("$.items[0].error").value("TIMEOUT"))
                .andExpect(jsonPath("$.items[0].attempts").value(2));
        String retry = DELIVERY + "/" + id + "/retry";
        mvc.perform(
                        post(retry)
                                .header("Authorization", STAFF)
                                .contentType("application/json")
                                .content("{\"attempts\":2}"))
                .andExpect(status().isForbidden());
        for (int code : List.of(200, 409))
            mvc.perform(
                            post(retry)
                                    .header("Authorization", OWNER)
                                    .contentType("application/json")
                                    .content("{\"attempts\":2}"))
                    .andExpect(status().is(code));
        var redrive = outbox.claim();
        assertEquals(1, redrive.cycle());
        assertEquals(first.event().eventId(), redrive.event().eventId());
        assertTrue(outbox.finish(redrive, Outcome.TRANSIENT_HTTP));
        assertNull(outbox.claim());
        db.update(
                "update cw_notification set available_at=now()-interval '1 second' where id=?", id);
        assertTrue(outbox.finish(outbox.claim(), Outcome.DELIVERED));
        assertNull(outbox.claim());
        mvc.perform(get(DELIVERY).header("Authorization", OWNER))
                .andExpect(jsonPath("$.dead").value(0))
                .andExpect(jsonPath("$.pending").value(0));
    }

    @Test
    void rejectedRecipientAndChangedRouteNeverCallTransport() {
        assertTrue(gate.active(PROJECT, "staff"));
        long id = send(PROJECT, "u.former", "test");
        var a = outbox.claim();
        assertEquals(id, a.id());
        assertEquals(Outcome.RECIPIENT_BLOCKED, outbox.dispatch(a));
        assertTrue(outbox.finish(a, Outcome.RECIPIENT_BLOCKED));
        long other = send(PROJECT, "staff", "test");
        db.update(
                "update cw_notification set destination=? where id=?",
                "http://127.0.0.1:9/old",
                other);
        assertEquals(Outcome.ROUTE_CHANGED, outbox.dispatch(outbox.claim()));
        db.update("update cw_space_project set enabled=false where project=?", PROJECT);
        assertFalse(gate.active(PROJECT, "staff"));
    }

    @Test
    void linkedMemberCannotBypassConsoleRevocation() {
        db.update(
                """
                insert into cw_account(username,display_name,password_hash)
                values ('duty-person','test','unusable')
                """);
        db.update(
                """
insert into cw_member(project,member,version,scope_id,profile,secret_hash,valid_until)
values (?,'duty-person',1,gen_random_uuid(),
  '{"role":"ADMIN","channel":"KEY","enabled":true,"rights":{"objects":["ticket/A"]}}',
  gen_random_uuid()::text, now()+interval '1 day')
""",
                PROJECT);
        db.update(
                """
                insert into cw_space_role(project,role_key,name,base_role,rights,max_in_flight)
                values (?,'audit','audit','REVIEWER',
                  '{"objects":["ticket/A"],"agents":["desk"],"documents":[]}',1)
                """,
                PROJECT);
        db.update(
                """
                insert into cw_space_grant(project,username,role_key,enabled,review_member)
                values (?,'duty-person','audit',true,'duty-person')
                """,
                PROJECT);
        assertTrue(gate.active(PROJECT, "duty-person"));
        db.update(
                "update cw_space_grant set enabled=false where project=? and"
                        + " username='duty-person'",
                PROJECT);
        assertFalse(gate.active(PROJECT, "duty-person"));
        db.update(
                "update cw_space_grant set enabled=true where project=? and username='duty-person'",
                PROJECT);
        db.update("update cw_account set enabled=false where username='duty-person'");
        assertFalse(gate.active(PROJECT, "duty-person"));
    }
}
