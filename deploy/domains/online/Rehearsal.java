import java.sql.*;
import java.util.Locale;

/** Isolated synthetic rehearsal only. Each run starts with a fresh cw_schema_105* V42 database. */
final class Rehearsal {
    private static String source;
    private static String target;
    private static final String RUN = "'13000000-0000-0000-0000-000000000001'";

    public static void main(String[] args) throws Exception {
        source = args[0];
        if (!source.matches("cw_schema_105[a-z0-9_]{1,22}")) throw new IllegalArgumentException("Expected a fresh rehearsal");
        target = source + "_online";
        switch (args[1]) {
            case "seed" -> seed();
            case "exercise" -> exercise();
            case "repair" -> repair();
            case "restored" -> restored();
            case "returned" -> returned();
            default -> throw new IllegalArgumentException("Unknown action");
        }
        System.out.println("PASS synthetic " + args[1]);
    }

    private static Connection open(String db, String domain) throws SQLException {
        String admin = System.getenv("CW_DB_USER");
        String user = domain == null ? admin : db + "_" + domain;
        String key = domain == null ? "CW_DB_PASSWORD"
                : db.equals(target) ? "CW_ONLINE_" + domain.toUpperCase(Locale.ROOT) + "_PASSWORD"
                : "CW_" + domain.toUpperCase(Locale.ROOT) + "_DB_PASSWORD";
        int port = Integer.parseInt(System.getenv().getOrDefault("CW_DB_PORT", "58487"));
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + port + "/" + db, user, System.getenv(key));
    }

    private static void sql(Connection c, String statement) throws SQLException {
        try (Statement s = c.createStatement()) { s.execute(statement); }
    }

    private static void check(Connection c, String predicate) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("select " + predicate)) {
            if (!rs.next() || !rs.getBoolean(1)) throw new AssertionError(predicate);
        }
    }

    private static void denied(Connection c, String code, String statement) throws SQLException {
        try {
            sql(c, statement);
            throw new AssertionError("Unexpected grant");
        } catch (SQLException expected) {
            if (!code.equals(expected.getSQLState())) throw expected;
        }
    }

    private static void seed() throws SQLException {
        try (Connection c = open(source, null)) {
            c.setAutoCommit(false);
            check(c, "not exists(select from runtime.cw_run) and not exists(select from model.cw_breaker)");
            sql(c, """
                insert into model.cw_breaker values ('lab','p','p','m',3,5,'2026-12-01 12:34:56.123456+00',true);
                insert into knowledge.cw_library_charge(project,kb,searched,tokens)
                  values ('lab','faq',true,18),('lab','docs',false,200);
                delete from knowledge.cw_library_charge where kb='docs';
                set local search_path to pg_catalog,studio,runtime,public;
                insert into cw_agent(project,agent_key,draft,revision) values('lab','line','{}',1);
                insert into cw_release(id,project,agent_key,revision,spec,created_by)
                values('11000000-0000-0000-0000-000000000001','lab','line',1,'{}','fixture');
                insert into cw_conversation(id,project,client,actor,agent_key)
                values('12000000-0000-0000-0000-000000000001','lab','fixture','operator','line');
                insert into cw_run(id,project,client,actor,agent_key,conversation_id,release_id,idem_key,request,status,due_at,seq)
                values('13000000-0000-0000-0000-000000000001','lab','fixture','operator','line',
                       '12000000-0000-0000-0000-000000000001','11000000-0000-0000-0000-000000000001',
                       'demo','{}','completed',now(),1);
                insert into cw_event(run_id,seq,kind,data) values
                  ('13000000-0000-0000-0000-000000000001',1,'answer.delta','{"text":"demo"}');
                """);
            c.commit();
        }
    }

    private static void exercise() throws SQLException {
        try (var old = open(source, "runtime"); var oldKb = open(source, "knowledge");
             var runtime = open(target, "runtime");
             var kb = open(target, "knowledge"); var tool = open(target, "tool")) {
            denied(old, "55000", "update cw_breaker set generation=5 where false");
            denied(oldKb, "55000", "delete from cw_library_charge where false");
            check(runtime, "active from cw_online_owner");
            check(runtime, "generation=5 and probing and open_until='2026-12-01 12:34:56.123456+00' from cw_breaker");
            sql(runtime, "update cw_breaker set generation=6,failures=0,open_until=null,probing=false where project='lab'");
            check(tool, "generation=6 and open_until is null from cw_breaker");
            denied(tool, "42501", "select * from cw_event_body");
            denied(kb, "42501", "select * from cw_release_snapshot");
            denied(runtime, "42501", "select * from cw_library_charge");
            denied(runtime, "42501", "update cw_online_owner set phase='RETURNED' where false");
            denied(runtime, "42501", "delete from cw_breaker where false");
            sql(kb, "insert into cw_library_charge(project,kb,searched,tokens) values('lab','docs',false,50)");
            check(kb, "max(id)=3 and sum(tokens)=68 from cw_library_charge");
            denied(kb, "42501", "update cw_library_charge set id=default where id=1");
            sql(kb, "delete from cw_library_charge where id in "
                    + "(select id from cw_library_charge where kb='absent' for update skip locked)");
            sql(runtime, "insert into cw_release_snapshot(project,release_id,agent_key,spec) "
                    + "values('lab'," + RUN + ",'line','{}')");
            sql(runtime, "insert into cw_event_body(run_id,seq,payload) values("
                    + RUN + ",1,'{\"text\":\"demo\"}')");
            sql(runtime, "insert into cw_event_body(run_id,seq,payload) values("
                    + RUN + ",3,jsonb_build_object('text',chr(10)||'工单完成'))");
            denied(runtime, "42501", "update cw_event_body set payload='{}' where false");
            String archive = "cw_online_guard.archive_event(" + RUN + ",1,'{\"text\":\"demo\"}')";
            denied(oldKb, "42501", "select " + archive);
            denied(old, "42501", "update cw_event set data='{}' where false");
            denied(old, "42501", "insert into cw_online_guard.cw_event_erasure values (" + RUN + ")");
            check(old, "not cw_online_guard.archive_event(" + RUN + ",1,'{}')");
            try (var master = open(source, null)) {
                sql(master, "update runtime.cw_run set status='running' where id=" + RUN);
                check(old, "not " + archive);
                sql(master, "update runtime.cw_run set status='completed',forgotten_at=now() where id=" + RUN);
                check(old, "not " + archive);
                sql(master, "update runtime.cw_run set forgotten_at=null where id=" + RUN);
                check(old, archive);
                check(old, "not cw_online_guard.archive_event(" + RUN + ",1,'{\"_cw_online_v1\":true}')");
                sql(master, "update runtime.cw_run set seq=4 where id=" + RUN);
                sql(master, "insert into runtime.cw_event(run_id,seq,kind,data) values"
                        + "(" + RUN + ",2,'answer.delta','{\"_cw_online_v1\":true}'),"
                        + "(" + RUN + ",3,'answer.delta','{\"_cw_online_v1\":true}'),"
                        + "(" + RUN + ",4,'answer.done','{\"other\":true}')");
            }
            check(old, "not cw_online_guard.archive_event(" + RUN + ",4,'{\"other\":true}')");
            old.setAutoCommit(false);
            sql(old, "delete from cw_event where run_id=" + RUN);
            check(old, "count(*)=1 from cw_online_guard.cw_event_erasure where run_id=" + RUN);
            sql(old, "delete from cw_online_guard.cw_event_erasure where run_id=" + RUN);
            check(old, "count(*)=0 from cw_online_guard.cw_event_erasure");
            old.rollback();
            check(old, "count(*)=4 from cw_event where run_id=" + RUN);
            check(old, "count(*)=0 from cw_online_guard.cw_event_erasure");
            old.rollback();
        }
    }

    /** Intentionally omit body 2 in exercise. One-row batches must commit only row 1 before stopping. */
    private static void repair() throws SQLException {
        try (var master = open(source, null); var owner = open(target, null); var runtime = open(target, "runtime")) {
            check(runtime, "phase='RETURNING' from cw_online_owner");
            check(master, "data->>'text'='demo' from runtime.cw_event where seq=1");
            check(master, "count(*)=2 from runtime.cw_event where data ? '_cw_online_v1'");
            denied(master, "55000", "update runtime.cw_event set data='{\"_cw_online_v1\":true}' where seq=1 and run_id=" + RUN);
            denied(runtime, "42501", "delete from cw_event_body where false");
            sql(owner, "insert into online.cw_event_body(run_id,seq,payload) values("
                    + RUN + ",2,'{\"text\":\"restored\",\"other\":[1,2]}')");
        }
    }

    private static void restored() throws SQLException {
        try (var master = open(source, null); var owner = open(target, null)) {
            check(master, "data='{\"text\":\"demo\"}' from runtime.cw_event where seq=1");
            check(master, "data='{\"text\":\"restored\",\"other\":[1,2]}' from runtime.cw_event where seq=2");
            check(master, "data->>'text'=chr(10)||'工单完成' from runtime.cw_event where seq=3");
            check(master, "kind='answer.done' and data='{\"other\":true}' from runtime.cw_event where seq=4");
            check(owner, "count(*)=3 from online.cw_event_body");
        }
    }

    private static void returned() throws SQLException {
        try (var owner = open(target, null); var master = open(source, null)) {
            check(owner, "not exists(select from online.cw_event_body) and not exists(select from online.cw_release_snapshot)");
            check(master, "to_regnamespace('cw_online_guard') is null");
        }
        try (var runtime = open(target, "runtime"); var old = open(source, "runtime");
             var kb = open(source, "knowledge")) {
            check(runtime, "not active from cw_online_owner");
            denied(runtime, "42501", "select * from cw_breaker");
            check(old, "generation=6 and failures=0 and open_until is null from cw_breaker");
            check(kb, "max(id)=3 and sum(tokens)=68 from cw_library_charge");
            sql(kb, "insert into cw_library_charge(project,kb,searched,tokens) values('lab','docs',false,10)");
            check(kb, "max(id)>3 and sum(tokens)=78 from cw_library_charge");
        }
    }
}
