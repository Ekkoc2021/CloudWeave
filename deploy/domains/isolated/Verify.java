import java.sql.*;
import java.util.*;

/** Check effective privileges, including explicit column grants and real negative SQL probes. */
final class Verify {
    static final String USER_SCHEMAS = "n.nspname not in ('pg_catalog','information_schema') and n.nspname !~ '^pg_'";

    static void run(Isolation s, boolean rehearsal) throws Exception {
        Layout.procedures(s,false);
        if (!s.online) Isolation.check("d".equals(s.one(
                "select attidentity from pg_attribute where attrelid='iam.cw_identity_log'::regclass and attname='id'")),
                "Identity audit inserts require a database-managed identity column");
        var expected = new TreeSet<String>();
        s.acl.values().forEach(m -> expected.addAll(m.keySet()));
        var tables = s.list("select n.nspname||'.'||c.relname from pg_class c join pg_namespace n "
                + "on n.oid=c.relnamespace where " + USER_SCHEMAS + " and c.relkind in ('r','p','v','m','f')"
                + " and not (n.nspname='public' and c.relname='flyway_schema_history')");
        same(expected, tables,"Nonlocal or missing table");
        verifyOwners(s);
        verifyRoutines(s);
        same(s.online ? Set.of() : Set.of("studio.cw_resource","studio.cw_resource_version",
                "studio.cw_cache_revision","iam.cw_inbox_task"), s.list("""
                select nspname||'.'||relname from pg_class c join pg_namespace n on c.relnamespace=n.oid
                where relrowsecurity and nspname not in ('pg_catalog','information_schema')
                """),"V42 RLS mismatch");
        Isolation.check(s.one("select count(*) from pg_foreign_server").equals("0"),"Unexpected foreign server");
        Isolation.check(s.list("select extname from pg_extension where extname not in ('plpgsql','vector','pgcrypto')").isEmpty(),
                "Unexpected extension");
        Isolation.check(s.list("""
                select conname from pg_constraint c join pg_class l on l.oid=c.conrelid
                join pg_class r on r.oid=c.confrelid where c.contype='f' and l.relnamespace<>r.relnamespace
                """).isEmpty(),"Cross-schema FK");
        Isolation.check(s.one("select count(*) from pg_constraint where contype='f' and convalidated")
                .equals(s.online ? "13" : "57"),"Unexpected V42 local FK set");
        Isolation.check(s.one("select count(*) from pg_trigger where not tgisinternal and tgenabled='O'")
                .equals(s.online ? "9" : "8"),"Unexpected trigger inventory");
        var bypass = s.list("""
                select proname from pg_proc p join pg_namespace n on n.oid=p.pronamespace
                join pg_roles a on a.oid=p.proowner where n.nspname not in ('pg_catalog','information_schema')
                and not exists(select from pg_depend d where d.classid='pg_proc'::regclass
                               and d.objid=p.oid and d.deptype='e')
                and (n.nspname='public' or a.rolcanlogin or a.rolsuper or a.rolbypassrls
                  or not coalesce(array_to_string(proconfig,',') like 'search_path=pg_catalog,%',false)
                  or (prosecdef and not (n.nspname='cw_online_guard'
                       and proname in ('archive_event','enqueue_erasure'))))
                """);
        Isolation.check(bypass.isEmpty(), "Unexpected routine privilege or path " + bypass);
        for (String client : s.clients) verifyRole(s, client, rehearsal);
        if (rehearsal) proveDriftDetection(s);
        System.out.println("PASS " + s.db + " tables=" + tables.size()
                + " localFK=" + s.one("select count(*) from pg_constraint where contype='f'")
                + " triggers=" + s.one("select count(*) from pg_trigger where not tgisinternal and tgenabled='O'")
                + " routines=" + s.one("select count(*) from pg_proc p join pg_namespace n on n.oid=p.pronamespace "
                        + "where n.nspname not in ('public','pg_catalog','information_schema')")
                + " sequences=" + s.one("select count(*) from pg_class c join pg_namespace n on n.oid=c.relnamespace "
                        + "where c.relkind='S' and n.nspname not in ('public','pg_catalog','information_schema')"));
    }

    /** A single leaked column must fail the same check used by verify. Never commit the grant. */
    static void proveDriftDetection(Isolation s) throws Exception {
        String actor = s.online ? "online_model" : "studio";
        String object = s.online ? "online.cw_library_charge" : "model.cw_usage";
        s.conn.setAutoCommit(false);
        try {
            s.exec("grant select (project) on " + object + " to " + s.login(actor));
            try {
                verifyRole(s,actor,false);
                throw new IllegalStateException("Privilege drift undetected");
            } catch (IllegalStateException rejected) {
                if (!rejected.getMessage().contains(object + ":SELECT:project")) throw rejected;
            }
        } finally {
            s.conn.rollback();
            s.conn.setAutoCommit(true);
        }
        verifyRole(s,actor,false);
        System.out.println("PASS rejected single-column drift and verified rollback " + actor);
    }

    static void verifyOwners(Isolation s) throws Exception {
        Set<String> owners = new TreeSet<>();
        for (var role : s.clients) {
            String owner = s.owner(role);
            Isolation.check(s.one("select count(*) from pg_roles where rolname='" + owner + "' and not "
                    + "(rolsuper or rolcanlogin or rolcreatedb or rolcreaterole or rolbypassrls or rolreplication "
                    + "or rolinherit) and not exists(select from pg_auth_members where member=pg_roles.oid)")
                    .equals("1"),"Privileged owner " + owner);
            for (String table : s.acl.get(role).keySet()) {
                if (!table.equals("online.cw_online_owner")) owners.add(table + ":" + owner);
            }
        }
        same(owners,s.list("""
                select n.nspname||'.'||c.relname||':'||pg_get_userbyid(c.relowner)
                from pg_class c join pg_namespace n on n.oid=c.relnamespace
                where n.nspname not in ('public','information_schema','pg_catalog') and n.nspname !~ '^pg_'
                  and c.relkind in ('r','p','v','m','f') and c.relname<>'cw_online_owner'
                """),"Wrong V42 object owner");
    }

    static void verifyRoutines(Isolation s) throws Exception {
        var references = java.util.regex.Pattern.compile("(?i)\\bcw_[a-z_]+\\b");
        var unsafe = java.util.regex.Pattern.compile("(?i)\\b(execute|dblink|postgres_fdw)\\b");
        try (var stmt = s.conn.createStatement(); var rows = stmt.executeQuery("""
                select n.nspname,p.proname,pg_get_userbyid(p.proowner),p.prosrc,array_to_string(p.proconfig,',')
                from pg_proc p join pg_namespace n on n.oid=p.pronamespace
                where n.nspname not in ('public','pg_catalog','information_schema')
                """)) {
            while (rows.next()) {
                String schema = rows.getString(1), name = rows.getString(2), body = rows.getString(4);
                String domain = switch (schema) {
                    case "online" -> "online_knowledge";
                    case "cw_online_guard" -> "runtime";
                    default -> schema;
                };
                Isolation.check(rows.getString(3).equals(s.owner(domain))
                                && rows.getString(5).replace(" ", "").equals("search_path=pg_catalog," + schema + ",pg_temp")
                                && !unsafe.matcher(body).find(),
                        "Unexpected routine owner, path or dynamic SQL " + name);
                Set<String> legal = new HashSet<>(Set.of("cw_online_guard"));
                for (String table : s.acl.get(domain).keySet()) legal.add(table.substring(table.indexOf('.')+1));
                for (String fn : s.procedures.get(domain))
                    legal.add(fn.substring(fn.indexOf('.') + 1, fn.indexOf('(')));
                var found = references.matcher(body);
                while (found.find()) Isolation.check(legal.contains(found.group().toLowerCase(Locale.ROOT)),
                        "Nonlocal relation or call " + name + " -> " + found.group());
            }
        }
    }

    static void verifyRole(Isolation s, String client, boolean rehearsal) throws Exception {
        String role = s.login(client);
        String partner = Isolation.database + (s.online ? "" : "_online");
        String schema = Isolation.schema(client);
        String allowed = "select nspname from pg_namespace n where " + USER_SCHEMAS
                + " and has_schema_privilege('" + role + "',n.oid,'USAGE')";
        Set<String> schemas = client.equals("runtime") ? Set.of("runtime","online","cw_online_guard","public")
                : Set.of(schema,"public");
        same(schemas,s.list(allowed),role + " schema grants");
        var approved = new TreeSet<String>();
        for (var item : s.acl.get(client).entrySet()) {
            var matcher = Isolation.GRANT.matcher(item.getValue());
            while (matcher.find()) {
                String grant = item.getKey() + ":" + Isolation.PRIV.get(matcher.group(1));
                String fields = matcher.group(2);
                if (fields == null) approved.add(grant);
                else for (String field : fields.substring(1,fields.length()-1).split(",")) approved.add(grant + ":" + field);
            }
        }
        String scope = " from pg_class c join pg_namespace n on n.oid=c.relnamespace ";
        var actual = s.list("select n.nspname||'.'||c.relname||':'||permission" + scope
                + "cross join unnest(array['SELECT','INSERT','UPDATE','DELETE','TRUNCATE','TRIGGER','REFERENCES']) permission "
                + "where " + USER_SCHEMAS + " and c.relkind in ('r','p','v','m','f')"
                + " and has_table_privilege('" + role + "',c.oid,permission)");
        actual.addAll(s.list("select n.nspname||'.'||c.relname||':'||x.privilege_type||':'||a.attname" + scope
                + "join pg_attribute a on a.attrelid=c.oid cross join lateral aclexplode(a.attacl) x where "
                + USER_SCHEMAS + " and x.grantee in (0,'" + role + "'::regrole)"));
        same(approved,actual,role + " table/column grants");
        Isolation.check(s.list("select c.relname" + scope + "where " + USER_SCHEMAS
                + " and case when c.relkind='S' then has_sequence_privilege('" + role + "',c.oid,'SELECT,USAGE,UPDATE') end").isEmpty(),
                "Unnecessary sequence privilege " + role);
        var fn = s.list("select n.nspname||'.'||proname||'('||oidvectortypes(proargtypes)||')' from pg_proc p "
                + "join pg_namespace n on n.oid=p.pronamespace where " + USER_SCHEMAS
                + " and (n.nspname<>'public' or left(proname,3)='cw_') and has_function_privilege('"
                + role + "',p.oid,'EXECUTE')");
        same(s.procedures.get(client),fn,role + " routine grants");
        try (var c = DriverManager.getConnection(Isolation.url + s.db,role,Isolation.password(client))) {
            String safe = """
                select count(*) from pg_roles where rolname=current_user and current_user=session_user
                  and not (rolsuper or rolbypassrls or rolcreaterole or rolcreatedb or rolreplication or rolinherit)
                  and not exists(select from pg_auth_members where member=pg_roles.oid)
                  and not has_database_privilege(current_database(),'CREATE,TEMP')
                  and not exists(select from pg_namespace n where has_schema_privilege(n.oid,'CREATE')
                    and n.nspname !~ '^pg_')
                """;
            Isolation.check(Isolation.values(c,safe).equals(List.of("1")), "Excessive privileges " + role);
            same(Set.of("pg_catalog," + schema + ",public"),Isolation.values(c,
                    "select array_to_string(current_schemas(false),',')"),role + " search_path");
            c.setAutoCommit(false);
            for (var scopeName : s.clients) {
                if (scopeName.equals(client)) continue;
                String target = s.acl.get(scopeName).keySet().stream()
                        .filter(t -> !s.acl.get(client).containsKey(t)).findFirst().orElseThrow();
                reject(c,"select * from " + target + " limit 0","42501");
            }
            reject(c,"create table " + schema + ".denied(id int)","42501");
            reject(c,"set role " + s.owner(client),"42501");
            c.rollback();
            if (rehearsal) probe(c,client);
        }
        try (var ignored = DriverManager.getConnection(Isolation.url + partner,role,Isolation.password(client))) {
            throw new IllegalStateException("Unexpected CONNECT " + role + " -> " + partner);
        } catch (SQLException ex) {
            if (!"42501".equals(ex.getSQLState())) throw ex;
        }
        System.out.println("PASS " + role + " " + approved.size() + " exact grants, DB and schema denial");
    }

    static void probe(Connection c, String client) throws SQLException {
        c.setAutoCommit(false);
        try {
            switch (client) {
                case "runtime" -> {
                    yes(c,"select cw_live_sources('lab',jsonb_build_array(jsonb_build_object('sourceId',source_id))) "
                            + "and not cw_live_sources('lab','[{\"sourceId\":\"00000000-0000-0000-0000-000000000000\"}]') "
                            + "and cw_flow_visible(null) and cw_flow_active(null) from cw_source_access where project='lab'");
                    Isolation.execute(c,"insert into cw_admission(id,project,actor,kind,decision,revision,lock_us)"
                            + " values(gen_random_uuid(),'check','agent','test','ALLOW',1,0)");
                    yes(c,"select cw_quota_window('check','requests',now()-interval '60 seconds')=1");
                    reject(c,"select cw_quota_window('check','tokens',now())","22023");
                    reject(c,"update cw_event set data='{}'","42501");
                    yes(c,"select cw_online_guard.archive_event(run_id,seq,data) from cw_event where seq=1");
                    Isolation.execute(c,"delete from cw_event where seq=1");
                    yes(c,"select count(*)=1 from cw_online_guard.cw_event_erasure");
                }
                case "tool" -> {
                    Isolation.execute(c,"update cw_mcp_registration set status='APPROVED' where project='lab'");
                    yes(c,"select count(*)=1 from cw_work_outbox where ref='MCP:line' and item->>'state'='APPROVED'");
                }
                case "model" -> {
                    Isolation.execute(c,"insert into cw_project_rate values('lab',2,"
                            + "'{\"prices\":{\"fixture/v1\":{\"input\":2,\"output\":3}},\"tpm\":12}')");
                    yes(c,"select rev=2 and used=0 from cw_meter_snapshot('lab','VERIFY')");
                    String ticket = "'17000000-0000-0000-0000-000000000001'::uuid";
                    yes(c,"select amount=27 and denial is null from cw_reserve_once('lab'," + ticket
                            + ",null,'TEST','fixture/v1',3,7,'VERIFY',12,true)");
                    for (int i=0; i<2; i++) {
                        Isolation.execute(c,"select * from cw_settle_once('lab'," + ticket
                                + ",3,1,9,'REPORTED','OK',12,(now() at time zone 'UTC')::date,27,false)");
                    }
                    yes(c,"select cost_nano=9 from cw_daily_cost where project='lab'");
                    yes(c,"select used=4 and used=detail from cw_meter_snapshot('lab','VERIFY')");
                    reject(c,"select cw_quota_window('lab','requests',now())","22023");
                }
                case "studio" -> {
                    yes(c,"select count(*)=10 from cw_resource where project='lab'");
                    reject(c,"insert into cw_resource(project,kind,resource_key,revision,enabled) "
                            + "values('lab','MODEL_POOL','unexpected',1,true)","42501");
                    Isolation.execute(c,"insert into cw_resource(project,kind,resource_key,revision,enabled) "
                            + "values('lab','MODEL_POOL','project',1,true)");
                    Isolation.execute(c,"insert into cw_resource_version(project,kind,resource_key,revision,config,created_by) "
                            + "values('lab','MODEL_POOL','project',1,'{}','probe')");
                    Isolation.execute(c,"update cw_resource set enabled=false where kind='POLICY' and project='lab'");
                    yes(c,"select count(*)=1 from cw_cache_revision where project='lab'");
                    reject(c,"insert into cw_cache_revision(project) values('direct')","42501");
                }
                case "iam" -> {
                    Isolation.execute(c,"insert into cw_audit(project,client,actor,action,target) values ('lab','c','a','x','y')");
                    Isolation.execute(c,"delete from cw_inbox_task where ref='MCP:line'");
                    Isolation.execute(c,"insert into cw_inbox_task(project,ref,requester,title,opened_at,state)"
                            + " values('lab','MCP:line','op','line',now(),'PENDING')");
                }
                case "online_model" -> yes(c,"select count(*)=1 from cw_breaker where project='lab'");
                case "online_knowledge" -> {
                    Isolation.execute(c,"insert into cw_library_charge(project,kb,searched,tokens) values ('lab','line',true,9)");
                    reject(c,"update cw_library_charge set id=default","42501");
                }
                case "knowledge" -> {
                    yes(c,"select count(*)=1 from cw_chunk where project='lab' and active");
                    yes(c,"select count(*)=2 and bool_and(kind='INGEST') and count(received_at)=1"
                            + " from cw_ingest_delivery");
                    yes(c,"select count(*)=1 from cw_ingest_delivery where received_at is null"
                            + " and dead_at is null and attempts=2 and next_at<=now()");
                }
                case "evaluation" -> {
                    yes(c,"select count(*)=1 from cw_eval_sample where target_run is not null");
                    yes(c,"select count(*)=2 and bool_and(kind='EVAL') and count(dead_at)=1 and count(lease)=1"
                            + " from cw_assessment_delivery");
                }
                default -> throw new IllegalArgumentException(client);
            }
        } finally {
            c.rollback();
        }
    }

    static void same(Set<String> expected, Collection<String> actual, String context) {
        var missing = new TreeSet<>(expected);
        missing.removeAll(actual);
        var extra = new TreeSet<>(actual);
        extra.removeAll(expected);
        Isolation.check(missing.isEmpty() && extra.isEmpty(),context + " missing " + missing + " extra " + extra);
    }
    static void yes(Connection c, String query) throws SQLException {
        Isolation.check(Isolation.values(c,query).equals(List.of("t")), "Functional probe failed " + query);
    }
    static void reject(Connection c, String sql, String state) throws SQLException {
        var mark = c.getAutoCommit() ? null : c.setSavepoint();
        try {
            Isolation.execute(c,sql);
            throw new IllegalStateException("Expected denial " + sql);
        } catch (SQLException denied) {
            if (!state.equals(denied.getSQLState())) throw denied;
            if (mark != null) c.rollback(mark);
        }
    }
}
