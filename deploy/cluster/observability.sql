-- Read-only. Inspect on the writer, not on a lagging standby.
select kind, count(*) filter (where sent_at is null and received_at is null and dead_at is null) as pending,
       count(*) filter (where sent_at is not null and received_at is null) as waiting_consumer,
       count(*) filter (where dead_at is not null) as dead,
       min(created_at) filter (where received_at is null) as oldest_unreceived
from cw_job_outbox group by kind;

select kind, id, attempts, last_error, next_at, dead_at
from cw_job_outbox where dead_at is not null order by dead_at limit 50;

select assessment, status, count(*), min(created_at) oldest
from cw_run where status in ('running','queued') group by assessment, status;
select project, epoch, changed_at from cw_cache_revision order by changed_at desc limit 50;
select application_name, state, count(*) from pg_stat_activity
where datname=current_database() group by application_name, state;
