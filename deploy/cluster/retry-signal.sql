-- psql -v id=<outbox UUID> -f retry-signal.sql. Redelivers only the wake-up.
\set ON_ERROR_STOP on
begin;
update cw_job_outbox set attempts=0, next_at=clock_timestamp(), last_error=null,
    dead_at=null, lease=null, sent_at=null
where id=:'id'::uuid and dead_at is not null and received_at is null
returning id,kind;
commit;
