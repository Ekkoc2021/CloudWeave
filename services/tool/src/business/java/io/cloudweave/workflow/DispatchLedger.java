package io.cloudweave.workflow;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.Identities;
import io.cloudweave.workflow.TicketOutbox.State;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.util.*;

/** Project-scoped read model. State changes never move the immutable approval-time cursor. */
@Service
public class DispatchLedger {
    private static final Set<String> PARAMETERS = Set.of("limit", "state", "cursor");
    private final JdbcTemplate db;
    private final Identities identities;

    DispatchLedger(JdbcTemplate db, Identities identities) {
        this.db = db;
        this.identities = identities;
    }

    record Page(
            List<Map<String, Object>> items,
            String nextCursor,
            long manualCount,
            Long oldestManualSeconds,
            boolean ageEstimated) {}

    record Query(State state, int limit, UUID before) {
        static Query parse(Map<String, String> parameters, int defaultLimit) {
            if (!PARAMETERS.containsAll(parameters.keySet()))
                throw Fault.invalid("请使用 state、limit 和 cursor 查询派单台账");
            String filter = parameters.getOrDefault("state", "");
            String cursor = parameters.getOrDefault("cursor", "");
            try {
                State state = filter.isEmpty() ? null : State.valueOf(filter);
                int limit = Integer.parseInt(parameters.getOrDefault("limit", "" + defaultLimit));
                if (limit < 1 || limit > 100) throw Fault.invalid("每页允许 1 至 100 条派单记录");
                if (cursor.isEmpty()) return new Query(state, limit, null);
                String prefix = prefix(state);
                if (!cursor.startsWith(prefix) || cursor.length() != prefix.length() + 36)
                    throw Fault.invalid("切换状态后请从第一页查询");
                UUID id = UUID.fromString(cursor.substring(prefix.length()));
                if (!cursor.equals(prefix + id)) throw Fault.invalid("派单游标格式不正确");
                return new Query(state, limit, id);
            } catch (IllegalArgumentException invalid) {
                throw Fault.invalid("请核对派单状态、每页条数和游标");
            }
        }

        private static String prefix(State state) {
            return (state == null ? "ALL" : state.name()) + ".";
        }

        String cursor(Map<String, Object> last) {
            return prefix(state) + last.get("id");
        }
    }

    // The legacy array endpoint never pays for queue statistics.
    public List<Map<String, Object>> list(Actor actor, Map<String, String> parameters) {
        authorize(actor);
        return rows(actor.project(), Query.parse(parameters, 100), false);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page page(Actor actor, Map<String, String> parameters) {
        authorize(actor);
        var query = Query.parse(parameters, 25);
        var items = rows(actor.project(), query, true);
        boolean more = items.size() > query.limit();
        if (more) items.removeLast();
        String cursor = more ? query.cursor(items.getLast()) : null;
        return db.queryForObject(
                """
                select count(*) pending, bool_or(manual_since is null) estimated,
                       floor(extract(epoch from statement_timestamp()
                         - min(coalesce(manual_since, approvals_at))))::bigint oldest
                from cw_dispatch where project=? and state='MANUAL'
                """,
                (rs, n) -> {
                    Long age = rs.getObject("oldest", Long.class);
                    return new Page(
                            items,
                            cursor,
                            rs.getLong("pending"),
                            age == null ? null : Math.max(0L, age),
                            rs.getBoolean("estimated"));
                },
                actor.project());
    }

    private void authorize(Actor actor) {
        actor.own();
        identities.fresh(actor);
    }

    private List<Map<String, Object>> rows(String project, Query query, boolean lookAhead) {
        String sql =
                """
                select id,flow_id,node,ticket,expected,state,version,checks,detail,reviewer,
                       approvals_at,undo_by,reason
                from cw_dispatch where project=?
                """;
        var args = new ArrayList<Object>();
        args.add(project);
        if (query.state() != null) {
            sql += " and state=?";
            args.add(query.state().name());
        }
        if (query.before() != null) {
            // Re-read in this project. Do not require the anchor to still be in its previous state.
            var time =
                    db.queryForList(
                                    "select approvals_at from cw_dispatch where project=? and id=?",
                                    Timestamp.class,
                                    project,
                                    query.before())
                            .stream()
                            .findFirst()
                            .orElseThrow(() -> Fault.invalid("派单游标无效，请刷新列表"));
            sql += " and (approvals_at,id) < (?,?)";
            args.add(time);
            args.add(query.before());
        }
        args.add(query.limit() + (lookAhead ? 1 : 0));
        return db.queryForList(sql + " order by approvals_at desc,id desc limit ?", args.toArray());
    }
}
