-- Comparable wall-time tail anchored on the last submitted request.
-- Only for dedicated synthetic load databases. Counts may differ from completion windows.
begin transaction isolation level repeatable read read only;
with bound as (
    select max(created_at)-interval '120 seconds' as cutoff
    from cw_admission where decision='ALLOW'
), timings as (
    select 'admission' as stage, created_at, lock_us from cw_admission where decision='ALLOW'
    union all
    select 'billing', created_at, lock_us from cw_usage
), cost as (
    select stage, count(*) as observations, round(avg(lock_us),2) as mean_us,
           percentile_disc(.50) within group(order by lock_us) as p50_us,
           percentile_disc(.95) within group(order by lock_us) as p95_us,
           percentile_disc(.99) within group(order by lock_us) as p99_us
    from timings cross join bound where created_at>cutoff
    group by stage
)
select json_object_agg(stage,row_to_json(cost)) from cost;
commit;
