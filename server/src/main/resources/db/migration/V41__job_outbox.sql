-- Messages are hints for durable jobs. No payload, tokens or request data leave PostgreSQL.
create table cw_job_outbox (
    id uuid primary key,
    kind text not null check (kind in ('INGEST','EVAL')),
    created_at timestamptz not null default clock_timestamp(),
    next_at timestamptz not null default clock_timestamp(),
    lease uuid,
    attempts integer not null default 0,
    sent_at timestamptz,
    received_at timestamptz,
    dead_at timestamptz,
    last_error varchar(80)
);
create index cw_outbox_next on cw_job_outbox(next_at,id)
    where dead_at is null and received_at is null;
create index cw_outbox_created on cw_job_outbox(created_at);
create index cw_queue_lane on cw_run(assessment,created_at) where status='queued';
