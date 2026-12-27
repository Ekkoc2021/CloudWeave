create table cw_breaker (
    project varchar(64) not null,
    policy_ref varchar(86) not null,
    provider varchar(64) not null,
    model varchar(128) not null,
    failures integer not null default 0,
    generation bigint not null default 0,
    open_until timestamptz,
    probing boolean not null default false,
    primary key(project,policy_ref,provider,model)
);
create table cw_attempt (
    id bigint generated always as identity primary key,
    run_id uuid not null references cw_run(id) on delete cascade,
    policy_ref varchar(86) not null,
    model_ref varchar(86) not null,
    attempt integer not null,
    outcome varchar(48) not null,
    duration_ms bigint not null,
    created_at timestamptz not null default clock_timestamp()
);
create index cw_attempt_run on cw_attempt(run_id,id);
