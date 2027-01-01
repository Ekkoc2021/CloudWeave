package io.cloudweave.registry;

import io.cloudweave.common.*;
import io.cloudweave.identity.Actor;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;

/** A reference always addresses an exact revision. Disabling the head disables every revision. */
@Service
public class Registry implements RegistryPort {



    private final JdbcTemplate db;
    private final Json json;
    private final Audit audit;

    Registry(JdbcTemplate db, Json json, Audit audit) {
        this.db = db;
        this.json = json;
        this.audit = audit;
    }

    public UUID epoch(String project) {
        return db.query("select epoch from cw_cache_revision where project=?",
                (rs, n) -> rs.getObject(1, UUID.class), project).stream().findFirst().orElse(null);
    }

    public <T> Item<T> head(String project, Kind kind, Class<T> type) {
        if (kind != Kind.GUARD && kind != Kind.MODEL_POOL) throw Fault.forbidden();
        return db.query("""
                select revision, enabled, v.config, v.created_at, v.created_by
                from cw_resource join cw_resource_version v using(project,kind,resource_key,revision)
                where project=? and kind=? and resource_key='project'
                """, (rs, n) -> new Item<>("project", rs.getLong(1), rs.getLong(1), rs.getBoolean(2),
                    json.read(rs.getString(3), type), rs.getTimestamp(4).toInstant(), rs.getString(5)),
                project, kind.name()).stream().findFirst().orElse(null);
    }

    @Transactional
    public <T> Item<T> save(Actor actor, Kind kind, String key, Change<T> change, Class<T> type) {
        actor.manage();
        Json.key(key);
        long rev = change.expectedRevision();
        int updated =
                rev == 0
                        ? db.update(
                                """
                                insert into cw_resource(project,kind,resource_key,revision,enabled)
                                values(?,?,?,1,?) on conflict do nothing
                                """,
                                actor.project(),
                                kind.name(),
                                key,
                                change.enabled())
                        : db.update(
                                """
update cw_resource set revision=revision+1,enabled=?
 where project=? and kind=? and resource_key=? and revision=? and (kind<>'SKILL' or enabled)
""",
                                change.enabled(),
                                actor.project(),
                                kind.name(),
                                key,
                                rev);
        if (updated != 1) throw Fault.conflict("版本已变更，请重新加载后保存");
        db.update(
                """
insert into cw_resource_version(project,kind,resource_key,revision,config,created_by)
values(?,?,?,?,?::jsonb,?)
""",
                actor.project(),
                kind.name(),
                key,
                rev + 1,
                json.write(change.config()),
                actor.user());
        String ref = key + "@" + (rev + 1);
        audit.record(
                actor,
                kind.name().toLowerCase(Locale.ROOT)
                        + (change.enabled() ? ".published" : ".disabled"),
                ref);
        return find(actor, kind, ref, type, false);
    }

    private static final String SELECT =
            """
            select v.resource_key,v.revision,r.revision,r.enabled,v.config,v.created_at,v.created_by
              from cw_resource r join cw_resource_version v using(project,kind,resource_key)
             where r.project=? and r.kind=?
            """;

    private <T> org.springframework.jdbc.core.RowMapper<Item<T>> mapper(Class<T> type) {
        return (rs, i) ->
                new Item<>(
                        rs.getString(1),
                        rs.getLong(2),
                        rs.getLong(3),
                        rs.getBoolean(4),
                        json.read(rs.getString(5), type),
                        rs.getTimestamp(6).toInstant(),
                        rs.getString(7));
    }

    public <T> List<Item<T>> list(Actor a, Kind kind, Class<T> type) {
        // The Model service also needs the active sealed pool for an ordinary inference caller.
        // The RPC endpoint restricts this kind to Model. Never enumerate historical credentials.
        if (kind == Kind.MODEL_POOL) {
            var active = head(a.project(), kind, type);
            return active == null ? List.of() : List.of(active);
        }
        a.manage();
        return db.query(
                SELECT + " order by v.resource_key,v.revision desc",
                mapper(type),
                a.project(),
                kind.name());
    }

    public <T> T resolve(Actor a, Kind kind, String ref, Class<T> type) {
        return find(a, kind, ref, type, true).config();
    }

    /** Read the live emergency switches and pinned contents in one snapshot. */
    public <T> Map<String, T> resolveAll(Actor a, Kind kind, List<String> refs, Class<T> type) {
        if (refs.isEmpty()) return Map.of();
        if (refs.size() > 32) throw Fault.invalid("一次最多读取 32 个引用");
        var tuples = new StringJoiner(",");
        var args = new ArrayList<Object>(List.of(a.project(), kind.name()));
        for (String ref : refs) {
            int at = separator(ref);
            tuples.add("(?,?)");
            args.add(ref.substring(0, at));
            args.add(Long.parseLong(ref.substring(at + 1)));
        }
        var result = new HashMap<String, T>();
        for (var item :
                db.query(
                        SELECT + " and (v.resource_key,v.revision) in (" + tuples + ")",
                        mapper(type),
                        args.toArray())) {
            if (!item.enabled()) throw new Fault(409, "RESOURCE_DISABLED", "引用的资源已停用");
            result.put(item.ref(), item.config());
        }
        if (!result.keySet().containsAll(refs)) throw Fault.missing();
        return result;
    }

    private static int separator(String ref) {
        if (ref == null || !ref.matches("[a-z][a-z0-9._-]{0,63}@[1-9][0-9]{0,17}"))
            throw Fault.invalid("请使用标识@版本号");
        return ref.indexOf('@');
    }

    private <T> Item<T> find(
            Actor a, Kind kind, String ref, Class<T> type, boolean requireEnabled) {
        int at = separator(ref);
        var item =
                db
                        .query(
                                SELECT + " and v.resource_key=? and v.revision=?",
                                mapper(type),
                                a.project(),
                                kind.name(),
                                ref.substring(0, at),
                                Long.parseLong(ref.substring(at + 1)))
                        .stream()
                        .findFirst()
                        .orElseThrow(Fault::missing);
        if (requireEnabled && !item.enabled())
            throw new Fault(409, "RESOURCE_DISABLED", "引用的资源已停用");
        return item;
    }
}
