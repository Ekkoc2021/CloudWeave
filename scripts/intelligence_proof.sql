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
), timings as (
  select round(sum(extract(epoch from finished_at-started_at)) /
           nullif(max(extract(epoch from finished_at))-min(extract(epoch from created_at)),0),3) as avg_running,
         round(1000*percentile_disc(.50) within group(order by extract(epoch from started_at-created_at)),2) queue_p50_ms,
         round(1000*percentile_disc(.95) within group(order by extract(epoch from started_at-created_at)),2) queue_p95_ms,
         round(1000*percentile_disc(.95) within group(order by extract(epoch from finished_at-started_at)),2) execution_p95_ms
  from cw_run
), service as (
  select run_id,max(db_lock_us) as max_db_us,max(elapsed_ms) as max_service_ms,max(lock_us) as max_usage_wait_us
  from cw_usage group by run_id
), strata as (
  select floor(extract(epoch from finished_at - min(r.created_at) over())/60)::int+1 as minute,
      extract(epoch from r.started_at - r.created_at) as queue,
      extract(epoch from r.finished_at - r.started_at) as executing,
      max_service_ms,max_usage_wait_us
  from cw_run r left join service on r.id=service.run_id
), correlated as (
  select r.id, a.lock_us admission_us, worker_metrics,
     extract(epoch from r.started_at-r.created_at)*1000 queue_ms,
     extract(epoch from r.finished_at-r.started_at)*1000 exec_ms,
     extract(epoch from r.finished_at-r.created_at)*1000 internal_ms,
     floor(extract(epoch from r.finished_at-min(r.created_at) over())/60)::int+1 as minute,
     (worker_metrics->>'gcMs')::bigint gc_ms,
     (worker_metrics->>'maxAcquireUs')::bigint acquire_us,
     (worker_metrics->>'billingUs')::bigint billing_us,
     (worker_metrics->>'maxBillingUs')::bigint billing_peak_us,
     (worker_metrics->>'acquires')::int leases, (worker_metrics->>'billingOps')::int billing_ops,
     service.max_service_ms, service.max_usage_wait_us, service.max_db_us
   from cw_run r join cw_admission a on a.id=r.id and a.project=r.project
   join service on service.run_id=r.id
), worst as (
  select minute,round(queue_ms,1) queue_ms, round(exec_ms,1) exec_ms,round(internal_ms,1) internal_ms,
         admission_us, acquire_us, billing_us, billing_peak_us, max_db_us, max_usage_wait_us,
         max_service_ms,gc_ms,leases,billing_ops
   from correlated order by internal_ms desc limit 25
), components as (
  select count(*) as tasks,count(max_db_us) as server_samples,
    count(*) filter(where worker_metrics is null or billing_ops<10 or leases<1) missing,
    percentile_disc(.95) within group(order by billing_us) billing_p95_us,
    percentile_disc(.99) within group(order by billing_us) billing_p99_us,
    percentile_disc(.99) within group(order by max_db_us) db_lock_peak_p99_us,
    percentile_disc(.99) within group(order by acquire_us) acquire_peak_p99_us,
    percentile_disc(.99) within group(order by gc_ms) gc_overlap_p99_ms,
    percentile_disc(.5) within group(order by leases) median_acquires,
    round(percentile_disc(.99) within group(order by queue_ms),1) queue_p99_ms,
    round(percentile_disc(.99) within group(order by exec_ms),1) exec_p99_ms
   from correlated
), timeline as (
  select minute, count(*) as finished,round(1000*max(queue),1) as max_queue_ms,
      round(1000*max(executing),1) as max_running_ms,max(max_service_ms) as max_inference_ms,
      max(max_usage_wait_us) as max_billing_lock_us from strata group by minute
)
select json_build_object('components',(select row_to_json(components) from components),'worst',(select json_agg(worst order by internal_ms desc) from worst),'timeline',(select json_agg(timeline order by minute) from timeline),'timings',(select row_to_json(timings) from timings),'runs',(select row_to_json(runs) from runs),
    'usage',(select json_agg(metrics order by origin,outcome) from metrics),
    'waits',(select json_agg(waits order by label) from waits),
    'deadlocks',deadlocks,'bytes',pg_database_size(current_database())) from pg_stat_database
    where datname=current_database();
commit;
