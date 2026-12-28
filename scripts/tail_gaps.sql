-- Dedicated, initially empty synthetic database only. Run AFTER traffic stops.
-- A gap in observed application writes cannot by itself distinguish host, network, JVM or PostgreSQL.
begin transaction isolation level repeatable read read only;
with marks as (
  select created_at as stamp from cw_event where created_at is not null
  union all select created_at from cw_admission
  union all select created_at from cw_usage
  union all select created_at from cw_run
  union all select started_at from cw_run where started_at is not null
  union all select finished_at from cw_run where finished_at is not null
), ordered as (
  select stamp,lag(stamp) over(order by stamp) as prev from marks
), initial as (
  select min(created_at) as first_at from cw_run
), gaps as (
  select prev,stamp,round(extract(epoch from stamp-prev)*1000,2) as silence_ms,
    round(extract(epoch from prev-first_at),3) as from_second
  from ordered cross join initial where prev>=first_at+interval '5 seconds'
  order by stamp-prev desc,prev limit 8
), concurrent as (
  select g.prev,g.stamp,g.silence_ms,g.from_second,
    count(*) filter(where r.started_at<=g.prev) as running,
    count(*) filter(where r.started_at>g.prev) as queued,
    max((worker_metrics->>'gcMs')::bigint) as max_gc_ms,
    max((worker_metrics->>'maxAcquireUs')::bigint) as max_acquire_us,
    max((worker_metrics->>'maxBillingUs')::bigint) as max_billing_us,
    max(u.max_db_us) as max_reserve_lock_us,
    max(u.max_trip_us) as max_snapshot_us,
    max(u.max_model_ms) as max_model_ms
  from gaps g left join cw_run r on r.created_at<=g.prev and r.finished_at>=g.stamp
  left join lateral (select max(db_lock_us) max_db_us,max(lock_us) max_trip_us,
                    max(elapsed_ms) max_model_ms from cw_usage where run_id=r.id) u on true
  group by g.prev,g.stamp,g.silence_ms,g.from_second
), cohort as (
  select g.from_second,g.silence_ms,g.running,g.queued,g.max_gc_ms,g.max_acquire_us,g.max_billing_us,
    g.max_reserve_lock_us,g.max_snapshot_us,g.max_model_ms,
    (select count(*) from cw_run where finished_at>=g.stamp and finished_at<g.stamp+interval '1 second') as next_second
  from concurrent g
)
select json_agg(cohort order by silence_ms desc,from_second) from cohort;
commit;
