package io.cloudweave.workflow;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@SpringBootTest(
        properties = {
            "cw.worker-enabled=false",
            "cw.model.chat-key=integration-test-only",
            "cw.clients[0].project=dispatch-a",
            "cw.clients[0].client=desk",
            "cw.clients[0].user=operator",
            "cw.clients[0].token=test-placeholder-for-dispatch-00001",
            "cw.clients[0].admin=true",
            "cw.clients[1].project=dispatch-a",
            "cw.clients[1].client=portal",
            "cw.clients[1].user=reader",
            "cw.clients[1].token=test-placeholder-for-dispatch-00002",
            "cw.clients[1].admin=false"
        })
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "CW_DB_TEST", matches = "true")
@Transactional
class DispatchLedgerTest {
    private static final String OWNER = "Bearer test-placeholder-for-dispatch-00001";
    private static final String VIEWER = "Bearer test-placeholder-for-dispatch-00002";
    private static final String URL = "/admin/dispatches";
    private static final Actor A = owner("dispatch-a");
    private static final Actor B = owner("dispatch-b");

    @Autowired JdbcTemplate db;
    @Autowired DispatchLedger ledger;
    @Autowired MockMvc mvc;

    private static Actor owner(String project) {
        return new Actor(project, "desk", "operator", true, Set.of(), Set.of());
    }

    /** Only passive states are inserted. An outbox worker cannot pick up these rows. */
    private void seed(Actor owner, int size, int manual, boolean tie) {
        db.update(
                """
                with sample as (
                  select gen_random_uuid() id, n, ?::text project from generate_series(1, ?) n
                ), flows as (
                  insert into cw_flow(id,project,client,actor,flow_key,revision,idem,payload,cursor_key,status,due_at)
                  select id,project,'desk','operator','lab',1,id::text,'{}','END','COMPLETED',now() from sample
                  returning id
                ), effects as (
                  insert into cw_flow_effect(flow_id,node,operation)
                  select id,'dispatch','DISPATCH_TICKET' from flows returning flow_id,node
                )
                insert into cw_dispatch(id,project,flow_id,node,ticket,expected,destination,
                    reviewer,reviewer_client,state,approvals_at,valid_until)
                select gen_random_uuid(),project,flow_id,node,'WO-TEST-'||n,1,'fixture',
                       'reviewer','desk',case when n<=? then 'MANUAL' else 'COMPENSATED' end,
                       now()-interval '1 day'+(case when ? then 0 else n end)*interval '1 second',now()
                from effects join sample on id=flow_id
                """,
                owner.project(),
                size,
                manual,
                tie);
    }

    @Test
    void manualFilterFindsThe101stItemAndKeepsLegacyArrayContract() throws Exception {
        seed(A, 101, 1, false);
        seed(B, 2, 2, true);
        mvc.perform(get(URL).header("Authorization", OWNER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(100));
        mvc.perform(get(URL).header("Authorization", OWNER).param("state", "MANUAL"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].ticket").value("WO-TEST-1"));
        mvc.perform(get(URL + "/page").header("Authorization", OWNER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.manualCount").value(1))
                .andExpect(jsonPath("$.items.length()").value(25))
                .andExpect(jsonPath("$.nextCursor").isString());
        mvc.perform(get(URL + "/page").header("Authorization", OWNER).param("state", "MANUAL"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].state").value("MANUAL"))
                .andExpect(jsonPath("$.ageEstimated").value(false))
                .andExpect(jsonPath("$.oldestManualSeconds").isNumber());
        mvc.perform(get(URL + "/page").header("Authorization", VIEWER))
                .andExpect(status().isForbidden());
        mvc.perform(get(URL).header("Authorization", OWNER).param("offset", "100"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void timeTiesAreStableAndCursorCannotCrossScopesEvenIfAnchorLeavesManualQueue() {
        seed(A, 101, 101, true);
        seed(B, 2, 1, true);
        var params = new HashMap<>(Map.of("state", "MANUAL", "limit", "10"));
        var seen = new HashSet<Object>();
        var page = ledger.page(A, params);
        String first = page.nextCursor();
        assertNotNull(first);
        assertThrows(Fault.class, () -> ledger.page(B, Map.of("state", "MANUAL", "cursor", first)));
        assertThrows(Fault.class, () -> ledger.page(A, Map.of("cursor", first)));
        var anchor = page.items().getLast().get("id");
        db.update("update cw_dispatch set state='COMPENSATED' where id=?", anchor);
        for (;;) {
            for (var item : page.items()) assertTrue(seen.add(item.get("id")));
            if (page.nextCursor() == null) break;
            params.put("cursor", page.nextCursor());
            page = ledger.page(A, params);
            assertEquals(100, page.manualCount());
        }
        assertEquals(101, seen.size());
    }

    @Test
    void manualClockMeasuresTheCurrentWaitWithLabelledLegacyFallback() {
        seed(A, 1, 1, false);
        var current = ledger.page(A, Map.of());
        assertFalse(current.ageEstimated());
        assertTrue(current.oldestManualSeconds() < 3600);
        db.update("update cw_dispatch set manual_since=null where project=?", A.project());
        var old = ledger.page(A, Map.of());
        assertTrue(old.ageEstimated());
        assertTrue(old.oldestManualSeconds() > 86000);
        db.update("update cw_dispatch set state='COMPENSATED' where project=?", A.project());
        var resolved = ledger.page(A, Map.of());
        assertEquals(0, resolved.manualCount());
        assertNull(resolved.oldestManualSeconds());
        db.update("update cw_dispatch set state='MANUAL' where project=?", A.project());
        assertFalse(ledger.page(A, Map.of()).ageEstimated());
    }
}
