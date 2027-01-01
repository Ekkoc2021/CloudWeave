create table @schema@.cw_audit_outbox (
    id uuid primary key, project text not null, client text not null, actor text not null,
    action text not null, target text not null, created_at timestamptz not null default clock_timestamp()
);
create index cw_audit_retry on @schema@.cw_audit_outbox(created_at,id);
