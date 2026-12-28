-- Only in the dedicated disposable ATOMIC lab after driver drain.
-- Keep all measurements for each exemplar on the SAME run. No identifiers leave the DB.
begin transaction isolation level repeatable read read only;
with tasks as (
    select 1 + floor(extract(epoch from r.finished_at-min(r.created_at) over())/60)::int as minute,
           r.id,
           round(extract(epoch from r.finished_at-r.created_at)*1000,1) as internal_ms,
           round(extract(epoch from r.started_at-r.created_at)*1000,1) as queue_ms,
           round(extract(epoch from r.finished_at-r.started_at)*1000,1) as exec_ms,
           a.lock_us as admission_us, r.worker_metrics as m
      from cw_run r join cw_admission a on a.id=r.id and a.project=r.project
), costs as (
    select minute,id,internal_ms,queue_ms,exec_ms,admission_us,
           (m->>'billingUs')::bigint as billing_us,
           (m->>'reserveLockUs')::bigint+(m->>'settleLockUs')::bigint as lock_us,
           (m->>'reserveServerUs')::bigint+(m->>'settleServerUs')::bigint as server_us,
           (m->>'maxAcquireUs')::bigint as borrow_peak_us,
           (m->>'gcMs')::bigint as gc_overlap_ms
      from tasks
), ranked as materialized (
    select *,row_number() over(partition by minute order by internal_ms desc,id) as position
      from costs
), minute_stats as (
    select minute,count(*) n,
           percentile_disc(.99) within group(order by internal_ms) as internal_p99_ms,
           percentile_disc(.99) within group(order by queue_ms) as queue_p99_ms,
           percentile_disc(.99) within group(order by exec_ms) as exec_p99_ms,
           percentile_disc(.99) within group(order by billing_us) as billing_p99_us,
           percentile_disc(.99) within group(order by lock_us) as cumulative_lock_p99_us
      from ranked group by minute
), samples as (
    select a.*,r.internal_ms,r.queue_ms,r.exec_ms,r.admission_us,r.borrow_peak_us,r.gc_overlap_ms,
           r.billing_us,r.lock_us,r.server_us-r.lock_us as work_us,
           r.billing_us-r.server_us as other_us,u.peak_service_ms
      from minute_stats a join ranked r on a.minute=r.minute and r.position=1
      left join lateral (select max(elapsed_ms) as peak_service_ms from cw_usage where run_id=r.id) u on true
)
select json_agg(samples order by minute) from samples;
commit;
