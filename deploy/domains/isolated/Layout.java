import java.util.*;

/** Local infrastructure and routine ownership. Only the nine named login profiles can connect. */
final class Layout {
    static final Set<String> DIRECT = Set.of("cw_live_sources","cw_flow_visible","cw_flow_active",
            "cw_quota_window","cw_meter_delta","cw_meter_snapshot","cw_meter_settle","cw_change_cost",
            "cw_reserve_once","cw_settle_once","archive_event");

    static void localPermissions(Isolation s) {
        for (String d : s.clients) {
            if (d.startsWith("online_")) continue;
            s.permit(d,d + ".cw_domain_outbox","SIUD");
            if (!d.equals("iam")) s.permit(d,d + ".cw_audit_outbox","SID");
        }
        String feed = s.online ? "runtime" : "tool";
        s.permit(feed,feed + ".cw_work_outbox","SID");
        s.permit(feed,feed + ".cw_work_index","SIUD");
        if (s.online) {
            for (String client : s.clients) s.permit(client,"online.cw_online_owner","S");
            s.permit("runtime","runtime.cw_request_second","SIUD");
            s.permit("runtime","runtime.cw_source_access","SIU");
            s.permit("runtime","runtime.cw_flow_access","SIU");
            s.permit("runtime","online.cw_event_body","SID");
            s.permit("runtime","online.cw_release_snapshot","SI");
            s.permit("runtime","cw_online_guard.cw_event_erasure","SD");
        } else {
            s.permit("iam","iam.cw_work_cursor","SIU");
            s.permit("iam","iam.cw_audit_receipt","SI");
            s.permit("model","model.cw_project_rate","SIU");
            s.permit("evaluation","evaluation.cw_assessment_delivery","SIUD");
            s.permit("knowledge","knowledge.cw_ingest_delivery","SIUD");
        }
    }

    static void create(Isolation s) throws Exception {
        for (String d : s.clients) {
            if (d.startsWith("online_")) continue;
            s.exec(Isolation.file("delivery.sql").replace("@schema@",d));
            if (!d.equals("iam")) s.exec(Isolation.file("audit.sql").replace("@schema@",d));
        }
        for (String client : s.clients) {
            for (String table : s.acl.get(client).keySet()) {
                if (table.equals("online.cw_online_owner")) continue;
                s.exec("alter table " + table + " owner to " + s.owner(client));
            }
        }
        procedures(s, true);
    }

    /** Resolve function signatures from the catalog; never grant EXECUTE on an entire schema. */
    static void procedures(Isolation s, boolean provision) throws Exception {
        Set<String> expected = new TreeSet<>();
        Partition.ROUTINES.forEach((owner, names) -> {
            String schema = owner.equals("both") ? (s.online ? "runtime" : "model") : owner;
            if (s.clients.contains(schema))
                for (String name : names.split(" ")) expected.add(schema + ".cw_" + name);
        });
        expected.add((s.online ? "runtime" : "tool") + ".cw_queue_work");
        if (s.online) expected.addAll(List.of("cw_online_guard.enqueue_erasure", "cw_online_guard.archive_event",
                "online.lock_only"));
        var signatures = s.list("""
            select n.nspname||'.'||p.proname||'('||oidvectortypes(p.proargtypes)||')'
            from pg_proc p join pg_namespace n on n.oid=p.pronamespace
            where n.nspname not in ('pg_catalog','information_schema','public')
            order by 1
            """);
        for (String signature : signatures) {
            Isolation.check(expected.remove(signature.substring(0,signature.indexOf('('))),
                    "Unexpected function or overload " + signature);
            String schema = signature.substring(0,signature.indexOf('.'));
            String name = signature.substring(schema.length() + 1,signature.indexOf('('));
            String client = switch(schema) {
                case "online" -> "online_knowledge";
                case "cw_online_guard" -> "runtime";
                default -> schema;
            };
            Isolation.check(s.clients.contains(client), "Unexpected function schema " + schema);
            if (DIRECT.contains(name)) s.procedures.get(client).add(signature);
            if (provision) {
                String prefix = "alter function " + signature;
                s.exec(prefix + " owner to " + s.owner(client));
                s.exec(prefix + " set search_path=pg_catalog," + schema + ",pg_temp");
                s.exec("revoke execute on function " + signature + " from public");
            }
        }
        Isolation.check(expected.isEmpty(), "Missing local functions " + expected);
    }
}
