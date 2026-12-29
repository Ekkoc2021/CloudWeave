import java.sql.*;
public class DispatchSample {
 public static void main(String[] args)throws Exception{
 String url = System.getenv("CW_DB_URL");
 if (!"isolated".equals(System.getenv("CW_SOAK")) || url == null
         || !url.matches("jdbc:postgresql://127[.]0[.]0[.]1:15431/cw_phase[0-9]+")) {
   throw new IllegalStateException("Use only a disposable cw_phase test database");
 }
 try(Connection c=DriverManager.getConnection(url,"cloudweave",System.getenv("CW_DB_PASSWORD"));Statement s=c.createStatement()){
 c.setAutoCommit(false);
 try(ResultSet rows=s.executeQuery("select count(*) from cw_dispatch where project='line-a'")){
    if (!rows.next() || rows.getInt(1)!=0)throw new IllegalStateException("Expected an empty ledger");
 }
 s.execute("create temporary table sample as select gen_random_uuid() as id,i,'WO-AUDIT-'||i as ticket from generate_series(1,101) as i");
 s.execute("""
 insert into cw_flow(id,project,client,actor,flow_key,revision,idem,payload,cursor_key,status,due_at)
 select x.id,'line-a',f.client,f.actor,f.flow_key,f.revision,'audit58-'||x.i,'{}','END','COMPLETED',now()-interval '2 hours'
 from sample x cross join (select * from cw_flow where project='line-a' and status='COMPLETED' limit 1) f
 """);
 s.execute("""
 insert into cw_flow_effect(flow_id,node,operation,target,revision) select id,'test','DISPATCH_TICKET',ticket,1 from sample
 """);
 s.execute("""
 insert into cw_dispatch(id,project,flow_id,node,ticket,expected,destination,reviewer,reviewer_client,state,approvals_at,valid_until)
 select gen_random_uuid(),'line-a',id,'test',ticket,1,'synthetic','review-fixture','fixture-only',
 case when i=1 then 'MANUAL' else 'COMPENSATED' end,now()-interval '4 hours'+i*interval '1 second',now()-interval '2 hours' from sample
 """);
 try(ResultSet rows=s.executeQuery("select state,count(*) from cw_dispatch where ticket like 'WO-AUDIT-%' group by state order by state")){
 while(rows.next())System.out.println(rows.getString(1)+"="+rows.getInt(2));}
 c.commit();
 }
 }
}
