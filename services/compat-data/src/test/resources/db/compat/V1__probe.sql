-- Only applied under the random cw_compat_* test schema.
create table probe_document (
    id uuid primary key,
    tenant text not null,
    project text not null,
    kb text not null,
    document_key text not null,
    active boolean not null,
    title text not null
);

-- Standalone copy of the outbox shape from V41. No dependency on cw_run.
create table cw_job_outbox (
    id uuid primary key,
    kind text not null check (kind in ('INGEST', 'EVAL')),
    created_at timestamptz not null default clock_timestamp(),
    next_at timestamptz not null default clock_timestamp(),
    lease uuid,
    attempts integer not null default 0,
    sent_at timestamptz,
    received_at timestamptz,
    dead_at timestamptz,
    last_error varchar(80)
);
create index cw_outbox_next on cw_job_outbox (next_at, id)
    where dead_at is null and received_at is null;
