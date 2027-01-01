create table @schema@.cw_domain_outbox (
    event_id uuid primary key, topic varchar(120) not null, payload jsonb not null,
    created_at timestamptz not null default clock_timestamp(), attempts int not null default 0 check(attempts>=0),
    retry_at timestamptz not null default now()
);
create index cw_domain_retry on @schema@.cw_domain_outbox(retry_at,created_at,event_id);
