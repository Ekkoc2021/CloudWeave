-- Dedicated synthetic line-a on PostgreSQL 16. Only fixed categories and counters leave the DB.
with target as (
  select hashtextextended('cw.billing.line-a',0) as key
), locks as materialized (
  select l.pid, l.granted, l.waitstart
  from pg_locks l, target t
  where l.locktype='advisory' and l.database=(select oid from pg_database where datname=current_database())
    and l.objsubid=1 and l.classid::bigint=((t.key>>32)&4294967295)
    and l.objid::bigint=(t.key&4294967295)
), owner as (
  select case when a.application_name='cw-tail-pulse' then 'pulse'
              when a.query ilike '%cw_reserve_once(%' then 'reserve'
              when a.query ilike '%cw_settle_once(%' then 'settle'
              when lower(trim(a.query))='commit' then 'commit'
              else 'other' end phase,
         case when a.state='idle in transaction' then 'idle_tx'
              when a.wait_event is null then 'unspecified'
              else a.wait_event_type||'.'||a.wait_event end event,
         greatest(0,round(extract(epoch from clock_timestamp()-a.xact_start)*1000))::int age_ms
  from locks join pg_stat_activity a using(pid) where granted
), waiting as (
  select count(*) n,
         coalesce(max(round(extract(epoch from clock_timestamp()-waitstart)*1000)),0)::int longest,
         count(*) filter(where cardinality(pg_blocking_pids(pid))>0) blocked
  from locks where not granted
)
select floor(extract(epoch from clock_timestamp())*1000)::bigint, w.n,w.longest,w.blocked,
       coalesce(o.phase,'none'),coalesce(o.event,'none'),coalesce(o.age_ms,0),
       (select count(*) from cw_run where status='queued' and project='line-a'),
       wal_sync,round(wal_sync_time::numeric,3),round(wal_write_time::numeric,3),wal_bytes
from waiting w cross join pg_stat_wal left join owner o on true
