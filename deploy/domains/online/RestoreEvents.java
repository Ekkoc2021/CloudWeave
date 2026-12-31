import java.sql.*;
import java.util.*;

/** Offline only. OnlineCutover holds the migration advisory lock and has revoked all Online writes. */
final class RestoreEvents {
    private static final String MARKERS = """
            kind='answer.delta' and jsonb_exists(data,'_cw_online_v1')
            """;
    private static final String ORIGINAL = """
            data='{"_cw_online_v1":true}'::jsonb
            """;
    private record Key(UUID runId, int seq) {}

    /** Fence even an already-started archiver that captured the payload before its permissions expired. */
    static void fence(Connection primary) throws SQLException {
        try (var st = primary.createStatement()) {
            st.execute("""
                    create or replace function cw_online_guard.reject_archive() returns trigger
                    language plpgsql set search_path=pg_catalog as $$
                    begin
                        raise exception 'Online event restore in progress' using errcode='55000';
                    end $$;
                    revoke execute on function cw_online_guard.reject_archive() from public;
                    create or replace trigger cutover_online_archive before insert or update on runtime.cw_event
                        for each row when (new.kind='answer.delta' and jsonb_exists(new.data,'_cw_online_v1'))
                        execute function cw_online_guard.reject_archive();
                    """);
        }
    }

    static void requireComplete(Connection primary) throws SQLException {
        try (var st = primary.createStatement();
             var row = st.executeQuery("select 1 from runtime.cw_event where " + MARKERS + " limit 1")) {
            if (row.next()) throw new IllegalStateException("Restore archived answer.delta events before rollback");
        }
    }

    static void restore(Connection primary, Connection online, int size) throws SQLException {
        if (size < 1 || size > 1000) throw new IllegalArgumentException("Unexpected batch size");
        long total = 0;
        int batches = 0;
        Key last = null;
        primary.setAutoCommit(false);
        online.setAutoCommit(false);
        while (true) {
            var keys = pending(primary, last, size);
            if (keys.isEmpty()) break;
            var bodies = lookup(online, keys);
            update(primary, keys, bodies);
            // Hold the Online row locks until the original payloads are durable on the primary.
            primary.commit();
            online.commit();
            total += keys.size();
            batches++;
            last = keys.getLast();
        }
        requireComplete(primary);
        primary.commit();
        online.commit();
        System.out.println("PASS restored answer.delta rows=" + total + " batches=" + batches
                + " remaining=0. Run rollback before restart");
    }

    private static List<Key> pending(Connection db, Key after, int size) throws SQLException {
        String cursor = after == null ? "" : " and (run_id,seq)>(?,?)";
        String sql = "select run_id,seq," + ORIGINAL + " from runtime.cw_event where " + MARKERS
                + cursor + " order by run_id,seq limit ? for update";
        try (var st = db.prepareStatement(sql)) {
            if (after != null) {
                st.setObject(1, after.runId());
                st.setInt(2, after.seq());
            }
            st.setInt(after == null ? 1 : 3, size);
            try (var rs = st.executeQuery()) {
                var keys = new ArrayList<Key>();
                while (rs.next()) {
                    if (!rs.getBoolean(3)) throw new IllegalStateException("Unexpected answer.delta marker");
                    keys.add(new Key(rs.getObject(1, UUID.class), rs.getInt(2)));
                }
                return keys;
            }
        }
    }

    private static void bindKeys(Connection db, PreparedStatement st, List<Key> keys) throws SQLException {
        st.setArray(1, db.createArrayOf("uuid", keys.stream().map(Key::runId).toArray()));
        st.setArray(2, db.createArrayOf("int4", keys.stream().map(Key::seq).toArray()));
    }

    private static Map<Key, String> lookup(Connection db, List<Key> keys) throws SQLException {
        try (var st = db.prepareStatement("""
                select b.run_id,b.seq,b.payload::text from online.cw_event_body b
                  join unnest(?::uuid[],?::int[]) as ids(run_id,seq) using (run_id,seq)
                 where jsonb_typeof(b.payload)='object' and not jsonb_exists(b.payload,'_cw_online_v1')
                   for share of b
                """)) {
            bindKeys(db, st, keys);
            var bodies = new HashMap<Key, String>();
            try (var rs = st.executeQuery()) {
                while (rs.next()) bodies.put(new Key(rs.getObject(1, UUID.class), rs.getInt(2)), rs.getString(3));
            }
            if (!bodies.keySet().containsAll(keys))
                throw new IllegalStateException("Missing or invalid Online payload. Stop and reconcile before retry");
            return bodies;
        }
    }

    private static void update(Connection db, List<Key> keys, Map<Key, String> bodies) throws SQLException {
        try (var st = db.prepareStatement("""
                update runtime.cw_event e set data=v.payload::jsonb
                  from unnest(?::uuid[],?::int[],?::text[]) v(run_id,seq,payload)
                 where e.run_id=v.run_id and e.seq=v.seq and e.kind='answer.delta' and e.""" + ORIGINAL
                + " returning e.data=v.payload::jsonb")) {
            bindKeys(db, st, keys);
            st.setArray(3, db.createArrayOf("text", keys.stream().map(bodies::get).toArray()));
            int count = 0;
            try (var rs = st.executeQuery()) {
                while (rs.next()) {
                    if (!rs.getBoolean(1)) throw new IllegalStateException("Event body mismatch");
                    count++;
                }
            }
            if (count != keys.size()) throw new IllegalStateException("Event batch size mismatch");
        }
    }
}
