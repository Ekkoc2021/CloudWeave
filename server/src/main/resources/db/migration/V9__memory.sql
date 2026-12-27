-- Keep an idempotency tombstone when the owner erases a conversation.
alter table cw_run add column forgotten_at timestamptz;
alter table cw_run add column memory_eligible boolean;
alter table cw_run add column context_trace jsonb;
alter table cw_run add column context_sources jsonb not null default '[]';
create table cw_viking_cleanup (
  session_id uuid primary key,
  run_id uuid not null unique references cw_run(id) on delete cascade,
  project varchar(64) not null,
  endpoint text not null,
  due_at timestamptz not null default clock_timestamp()+interval '2 minutes'
);
create index cw_viking_due on cw_viking_cleanup(due_at);
