-- Only for the dedicated initially empty intelligence_soak lab after the clients stop.
-- No prompts, tool results, actor identifiers or credentials leave PostgreSQL.
begin transaction isolation level repeatable read read only;
with events as (
  select run_id, min(seq) as first_seq,max(seq) as last_seq,count(*) as n,
      count(*) filter(where kind = 'run.completed') as completed,
      max(seq) filter(where kind = 'run.completed') as end_seq,
      count(*) filter(where kind = 'answer.delta') as deltas,
      count(*) filter(where kind = 'studio.fallback') as fallback,
      count(*) filter(where kind = 'studio.prepare' and data->'skills'->>0 like 'core-%'
          and data->'skills'->>1 like 'repair-%' and jsonb_array_length(data->'skills')=2) as selected,
      count(*) filter(where kind = 'studio.search' and data->'names' = '["biz_joint"]'::jsonb) as hits,
      array_agg(data->>'name' order by seq) filter(where kind = 'studio.tool') as calls
  from cw_event group by run_id
), runs as (
  select count(*) as total,sum(e.n) as events,
    count(*) filter(where status <> 'completed' or answer is distinct from 'OK [1]') as failed,
    count(*) filter(where status in ('running','queued')) as unfinished,
    count(*) filter(where e.first_seq is distinct from 1 or e.last_seq is distinct from r.seq
      or e.n <> r.seq or e.completed<>1 or e.end_seq<>r.seq or e.deltas<>1) as bad_events,
    count(*) filter(where e.calls is distinct from array['search_tools','biz_joint']
      or e.selected<>1 or e.hits<>1 or e.fallback<>0) as bad_route
  from cw_run r left join events e on r.id=e.run_id
), metrics as (
  select origin,outcome,count(*) as entries,count(distinct run_id) as runs
  from cw_usage group by origin,outcome
), waits as (
  select label, count(*) as entries, percentile_disc(.5) within group(order by lock_us) p50_us,
      percentile_disc(.95) within group(order by lock_us) p95_us,
      percentile_disc(.99) within group(order by lock_us) p99_us
  from (select 'admission' label,lock_us from cw_admission union all
        select 'meter',lock_us from cw_usage) t group by label
)
select json_build_object('runs',(select row_to_json(runs) from runs),
    'usage',(select json_agg(metrics order by origin,outcome) from metrics),
    'waits',(select json_agg(waits order by label) from waits),
    'deadlocks',deadlocks,'bytes',pg_database_size(current_database())) from pg_stat_database
    where datname=current_database();
commit;
