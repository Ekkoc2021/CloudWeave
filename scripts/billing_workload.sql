-- Classify SQL traffic without exporting query text, parameters, entity IDs or plans.
-- Cumulative counters include setup and the overhead of the lab itself.
begin transaction isolation level repeatable read read only;
with workload as (
  select case
    when q ~ '^begin' then 'begin'
    when q ~ '^select [*] from cw_(reserve|settle)_once' then 'atomic'
    when q like '%pg_stat_activity%' or q like '%pg_stat_statements%' then 'instrumentation'
    when q like '%cw_admission%' or q like '%advisory_xact_lock%' then 'admission_or_lock'
    when q like '%cw_event%' then 'events'
    when q like '%cw_resource%' then 'registry'
    when q like '%cw_release%' or q like '%cw_agent%' then 'catalog'
    when q like '%cw_run%' then 'runs'
    when q like '%cw_usage%' then 'usage'
    else 'other' end as category, s.*
  from (select lower(trim(query)) q,calls,total_exec_time,max_exec_time,shared_blks_read,
               shared_blks_hit,wal_bytes from pg_stat_statements
        where dbid=(select oid from pg_database where datname=current_database()) and toplevel) s
), agg as (
  select category,sum(calls) calls,round(sum(total_exec_time)::numeric,2) elapsed_ms,
    round(max(max_exec_time)::numeric,2) max_ms,sum(shared_blks_read) block_reads,
    sum(shared_blks_hit) shared_hits,sum(wal_bytes) wal_bytes
  from workload group by category
)
select json_agg(agg order by calls desc) from agg;
commit;
