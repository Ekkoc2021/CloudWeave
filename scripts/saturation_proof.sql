-- Only for a dedicated empty-at-start synthetic lab database after the clients stop.
-- Verify the full database (including any unexpected runs), independently of client counters.
begin transaction isolation level repeatable read read only;

with checked as (
    select r.id, r.status, r.answer, r.seq, count(e.seq) as events,
           min(e.seq) as first_seq, max(e.seq) as last_seq,
           count(*) filter (where e.kind = 'run.completed') as terminals,
           max(e.seq) filter (where e.kind = 'run.completed') as terminal_seq
    from cw_run r left join cw_event e on r.id = e.run_id
    group by r.id, r.status, r.answer, r.seq
)
select count(*) as runs, sum(events) as event_count,
       count(*) filter (where status is distinct from 'completed') as bad_status,
       count(*) filter (where answer is distinct from 'OK [1]') as bad_answer,
       count(*) filter (where first_seq is distinct from 1 or last_seq is distinct from seq
                        or events <> seq) as missing_events,
       count(*) filter (where terminals <> 1 or terminal_seq is distinct from seq) as wrong_terminal,
       count(*) filter (where status in ('queued','running')) as backlog
from checked;

select deadlocks, xact_rollback, temp_bytes, pg_database_size(current_database()) as database_bytes
from pg_stat_database where datname = current_database();

-- Equal record counts. These are not ten-minute windows.
with moments as (
    select 'admission' as stage, ntile(4) over(order by created_at, id) as part, lock_us
    from cw_admission
    union all
    select 'billing', ntile(4) over(order by created_at, id), lock_us from cw_usage
)
select stage, part, count(*) as samples, round(avg(lock_us),1) as mean_us,
       percentile_disc(.50) within group(order by lock_us) as p50_us,
       percentile_disc(.95) within group(order by lock_us) as p95_us,
       percentile_disc(.99) within group(order by lock_us) as p99_us
from moments group by stage, part order by stage, part;

commit;
