import java.nio.file.Files;
import java.util.*;

final class Partition {
    static void foreignKeys(Isolation s, boolean apply) throws Exception {
        var edges = s.list("""
            select child.relname||' '||parent.relname||' '||c.conname||' '||pg_get_constraintdef(c.oid)
            from pg_constraint c join pg_class child on child.oid=c.conrelid
            join pg_class parent on parent.oid=c.confrelid
            where c.contype='f' and child.relnamespace='public'::regnamespace
            order by child.relname,c.conname
            """);
        var crosses = new ArrayList<String>();
        for (String edge : edges) {
            var columns = edge.split(" ",4);
            if (!Isolation.HOME.get(columns[0]).equals(Isolation.HOME.get(columns[1]))) {
                crosses.add(edge);
                if (apply) s.exec("alter table public." + columns[0] + " drop constraint " + columns[2]);
            }
        }
        Isolation.check(crosses.equals(Files.readAllLines(java.nio.file.Path.of("v42.cross-fk.txt")))
                && edges.size() == 86, "Unknown V42 dependency; review the owner and replacement before provision");
        if (!apply) {
            Files.write(Isolation.home.resolve("cross-fk.txt"), crosses);
            System.out.println("V42 foreign keys=" + edges.size() + " cross=" + crosses.size());
        }
    }

    /** Each swap happens inside a sealed staging database. RESTRICT catches overlooked dependencies. */
    static void move(Isolation s) throws Exception {
        foreignKeys(s,true);
        s.exec(Isolation.file(s.online ? "runtime.sql" : "control.sql"));
        String queue = s.online ? "runtime" : "tool";
        s.exec(Isolation.file("queue.sql").replace("@schema@", queue)
                .replace("@category@", s.online ? "ref like 'FLOW:%'" : "ref like 'MCP:%' or ref like 'TOOL:%'"));
        var drop = new ArrayList<String>();
        for (var entry : Isolation.HOME.entrySet()) {
            String table = entry.getKey();
            String client = Isolation.HOT.getOrDefault(table,entry.getValue());
            if (s.clients.contains(client)) {
                s.exec("alter table public." + table + " set schema " + Isolation.schema(client));
            } else drop.add("public." + table);
        }
        s.exec("drop table " + String.join(",",drop) + " restrict");
        relocate(s);
        if (s.online) {
            s.exec(Isolation.file("online.sql"));
            s.exec("insert into online.cw_online_owner(source_db,phase) values('" + Isolation.database + "','ACTIVE')");
        } else {
            s.exec("alter table model.cw_quota_second add constraint token_counter_only check (metric='tokens')");
            s.exec("alter table studio.cw_resource enable row level security");
            s.exec("alter table studio.cw_resource_version enable row level security");
            for (String t : List.of("cw_resource","cw_resource_version"))
                s.exec("create policy registry on studio." + t + " to " + s.login("studio")
                        + " using (kind in ('MODEL','POLICY','SKILL','WORKFLOW','LAUNCH','TEMPLATE',"
                        + "'MEMORY','GUARD','QUOTA','RETRIEVAL'))");
            s.exec(Isolation.file("model-pool.sql"));
            s.exec("alter table studio.cw_cache_revision enable row level security");
            s.exec("create policy read_epoch on studio.cw_cache_revision for select to " + s.login("studio") + " using (true)");
            s.exec("create policy derived on studio.cw_cache_revision to " + s.login("studio") + " using(pg_trigger_depth()>0)");
            s.exec("alter table iam.cw_inbox_task enable row level security");
            s.exec("create policy consume on iam.cw_inbox_task to " + s.login("iam") + " using (true)");
        }
    }

    static final Map<String,String> ROUTINES = Map.of(
            "model","track_tokens meter_snapshot meter_settle change_cost reserve_once settle_once",
            "runtime","dispatch_manual_clock track_admission flow_visible flow_active drop_tool_results live_sources unpin_forgotten index_flow_task",
            "studio","touch_cache", "tool","index_tool_task index_mcp_task",
            "knowledge","drop_heat", "both","meter_delta reset_seconds quota_window");

    static void relocate(Isolation s) throws Exception {
        var expected = new TreeSet<String>();
        ROUTINES.values().forEach(names -> Arrays.stream(names.split(" ")).forEach(n -> expected.add("cw_" + n)));
        var routines = s.list("select proname from pg_proc where pronamespace='public'::regnamespace and left(proname,3)='cw_'");
        Isolation.check(routines.size() == 21 && expected.equals(new TreeSet<>(routines)), "Unexpected V42 routine");
        for (var entry : ROUTINES.entrySet()) {
            String domain = entry.getKey().equals("both") ? (s.online ? "runtime" : "model") : entry.getKey();
            for (String name : entry.getValue().split(" ")) {
                String filter = " from pg_proc where pronamespace='public'::regnamespace and proname='cw_" + name
                        + "' and not prosecdef";
                String id = "public.cw_" + name + "(" + s.one("select oidvectortypes(proargtypes)" + filter) + ")";
                if (!s.clients.contains(domain)) {
                    s.exec("drop function " + id + " restrict");
                    continue;
                }
                // Preserve trigger OIDs and the original checked SQL, replacing only the named local dependencies.
                s.exec("set local search_path=pg_catalog," + domain + ",public");
                String definition = s.one("select pg_get_functiondef(oid)" + filter);
                switch (name) {
                    case "index_flow_task","index_mcp_task","index_tool_task" ->
                            s.exec(swap(definition,"cw_inbox_task","cw_work_index"));
                    case "live_sources" -> s.exec(swap(swap(definition,"cw_chunk","cw_source_access"),"c.id=","c.source_id="));
                    case "flow_active" -> s.exec(swap(definition,
                            "cw_resource m on m.project=w.project and m.kind='WORKFLOW' and m.resource_key=w.flow_key",
                            "cw_flow_access m on m.project=w.project and m.flow_key=w.flow_key"));
                    case "meter_snapshot" -> s.exec(swap(definition,
                            "from cw_resource r join cw_resource_version v using(project,kind,resource_key,revision)\n"
                            + "      where r.project=p and r.kind='QUOTA' and r.resource_key='project'",
                            "from cw_project_rate v where v.project=p"));
                    case "meter_delta","reset_seconds" -> {
                        if (s.online) s.exec(swap(definition,"cw_quota_second","cw_request_second"));
                    }
                    case "quota_window" -> s.exec(Isolation.file("window.sql")
                            .replace("@metric@", s.online ? "requests" : "tokens")
                            .replace("@counter@", s.online ? "cw_request_second" : "cw_quota_second")
                            .replace("@detail@", s.online
                                    ? "count(*) from cw_admission where decision='ALLOW' and"
                                    : "coalesce(sum(input_tokens::bigint+output_tokens),0) from cw_usage where"));
                }
                s.exec("alter function " + id + " set schema " + domain);
                s.exec("set local search_path=pg_catalog,public");
            }
        }
    }
    static String swap(String sql, String before, String after) {
        Isolation.check(sql.contains(before), "V42 function body changed " + before);
        return sql.replace(before,after);
    }
}
