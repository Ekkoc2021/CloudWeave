-- Dedicated empty lab only. Run after the client drain. No statement text or business data exported.
begin transaction isolation level repeatable read read only;
with spans as materialized (
  select phase, ticket, wait_us,
         round(extract(epoch from ready_at-entered_at)*1000000)-wait_us work_us,
         round(extract(epoch from pg_xact_commit_timestamp(xmin)-ready_at)*1000000) to_stamp_us
  from cw_meter_span
), phase_stats as (
  select phase, count(*) calls,count(to_stamp_us) tracked,
    percentile_disc(array[.5,.95,.99,1]) within group(order by wait_us) lock_us,
    percentile_disc(array[.5,.95,.99,1]) within group(order by work_us) work_us,
    percentile_disc(array[.5,.95,.99,1]) within group(order by to_stamp_us) to_stamp_us
  from spans group by phase
), tasks as materialized (
  select id, floor(extract(epoch from finished_at-min(created_at) over())/60)::int+1 as minute,
         round(extract(epoch from finished_at-created_at)*1000,1) internal_ms,
         round(extract(epoch from started_at-created_at)*1000,1) queue_ms,
         worker_metrics m
  from cw_run
), peak as (
  select * from tasks order by internal_ms desc limit 25
), details as (
  select p.minute,p.internal_ms,p.queue_ms,p.m as intervals,
         max(wait_us) lock_us,max(work_us) work_us,max(to_stamp_us) to_stamp_us
  from peak p join cw_usage u on u.run_id=p.id left join spans s on s.ticket=u.id
  group by p.id,p.minute,p.internal_ms,p.queue_ms,p.m
), client as (
  select minute,phase,
    (m->>(phase||'Count'))::bigint n,
    (m->>(phase||'LockUs'))::bigint l,
    (m->>(phase||'ClientUs'))::bigint c,
    (m->>(phase||'ServerUs'))::bigint s,
    (m->>(phase||'CommitUs'))::bigint f,
    (m->>(phase||'PeakExtraUs'))::bigint x
  from tasks cross join (values ('reserve'),('settle')) v(phase)
), components as (
  select phase,sum(n) calls,
    round(sum(c)/sum(n),1) client_avg_us,round(sum(l)/sum(n),1) lock_avg_us,
    round(sum(s-l)/sum(n),1) work_avg_us,round(sum(f)/sum(n),1) explicit_finish_avg_us,
    round(sum(c-s-f)/sum(n),1) remainder_avg_us,
    percentile_disc(array[.5,.95,.99,1]) within group(order by x) task_peak_remainder_us,
    percentile_disc(array[.5,.95,.99,1]) within group(order by f) task_explicit_finish_us
  from client where n>0 group by phase
), windows as (
  select t.minute,count(distinct t.id) tasks, max(internal_ms) slowest_ms,
         max(wait_us) lock_us,max(work_us) work_us,max(to_stamp_us) to_stamp_us,
         max(greatest((m->>'reservePeakExtraUs')::bigint,(m->>'settlePeakExtraUs')::bigint)) extra_us
  from tasks t join cw_usage u on u.run_id=t.id left join spans s on s.ticket=u.id group by t.minute
), db as (
 select xact_commit,xact_rollback,deadlocks,blks_read,temp_bytes from pg_stat_database where datname=current_database()
), statements as (
 select sum(calls) calls,sum(calls) filter(where query ~* '^[[:space:]]*begin') as begins,
    sum(calls) filter(where query ~* '^[[:space:]]*select [*] from cw_(reserve|settle)_once') as atomic_calls
 from pg_stat_statements where dbid=(select oid from pg_database where datname=current_database()) and toplevel
)
select json_build_object('database',(select row_to_json(db) from db),
 'statements',(select row_to_json(statements) from statements),
 'phases',(select json_agg(phase_stats order by phase) from phase_stats),
 'components',(select json_agg(components order by phase) from components),
 'worst',(select json_agg(details order by internal_ms desc) from details),
 'windows',(select json_agg(windows order by minute) from windows));
commit;
