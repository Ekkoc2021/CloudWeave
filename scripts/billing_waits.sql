-- psql -XqAt. Dedicated disposable PG16 database. Observe one minute per invocation.
-- Include idle-in-transaction to see locks retained across client round trips.
with active as (
 select case when query ilike '%cw_reserve_once(%' then 'reserve'
             when query ilike '%cw_settle_once(%' then 'settle'
             when lower(trim(query))='commit' then 'commit'
             else 'other' end phase,
        case when state='idle in transaction' then 'client_in_tx'
             when wait_event is null then 'unclassified'
             else wait_event_type||'.'||wait_event end as wait
 from pg_stat_activity where datname=current_database() and pid<>pg_backend_pid()
  and backend_type='client backend' and state in ('active','idle in transaction')
), occupancy as (select phase||'/'||wait kind,count(*) n from active group by 1)
select json_build_object('t',extract(epoch from clock_timestamp()),'events',
    coalesce((select json_object_agg(kind,n) from occupancy),'{}'::json))
\watch interval=0.2 count=300
