-- Database time drives the rolling windows on every replica.
create table cw_admission(
  id uuid primary key, project varchar(64) not null, actor varchar(64) not null,
  kind text not null, decision text not null, revision bigint not null,
  lock_us bigint not null, created_at timestamptz not null default clock_timestamp(),
  lease_until timestamptz
);
create index cw_admission_window on cw_admission(project,created_at desc);
create index cw_search_lease on cw_admission(lease_until) where lease_until is not null;
alter table cw_run add column finished_at timestamptz;
alter table cw_run add column idle_seconds integer not null default 0;
alter table cw_run add column progress_at timestamptz;
create index cw_run_observe on cw_run(project,created_at desc);
create index cw_conversation_latest on cw_run(conversation_id,created_at desc);

create table cw_usage(
  id uuid primary key, project varchar(64) not null, run_id uuid references cw_run,
  origin text not null, model text not null, revision bigint not null, decision text not null,
  input_rate bigint not null, output_rate bigint not null,
  reserved_input integer not null, reserved_output integer not null,
  input_tokens int not null, output_tokens int not null, cost_nano bigint not null,
  basis text not null, outcome text not null, lock_us bigint not null, elapsed_ms bigint,
  created_at timestamptz not null
);
create index cw_usage_window on cw_usage(project,created_at desc);
create index cw_usage_run on cw_usage(run_id) where run_id is not null;
create table cw_daily_cost(
  project varchar(64) not null, day date not null, cost_nano bigint not null,
  primary key(project,day)
);
