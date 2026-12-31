-- The migration owner is the only role that can switch writers. The application cannot.
create schema online;
revoke all on schema public from public;
create table online.cw_online_owner (
    singleton boolean primary key default true check (singleton),
    source_db text not null,
    phase text not null check (phase in ('PREPARED','ACTIVE','RETURNING','RETURNED')),
    active boolean generated always as (phase='ACTIVE') stored
);
create table online.cw_breaker (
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
create table online.cw_library_charge (
    id bigint generated always as identity primary key,
    project varchar(64) not null,
    kb varchar(64) not null,
    searched boolean not null,
    tokens int not null check(tokens >= 0),
    charged_at timestamptz not null default statement_timestamp()
);
create index cw_library_window on online.cw_library_charge(project,kb,charged_at);
create index cw_library_expiry on online.cw_library_charge(charged_at);
create table online.cw_event_body (
    run_id uuid not null,
    seq integer not null,
    payload jsonb not null,
    created_at timestamptz not null default clock_timestamp(),
    primary key(run_id,seq)
);
create table online.cw_release_snapshot (
    project text not null,
    release_id uuid not null,
    agent_key text not null,
    spec jsonb not null,
    created_at timestamptz not null default clock_timestamp(),
    primary key(project,release_id)
);

-- PostgreSQL requires an UPDATE privilege to allow SELECT ... FOR UPDATE.
-- The knowledge cleaner may take row locks but never mutate charge identities.
create function online.lock_only() returns trigger language plpgsql set search_path=pg_catalog as $$
begin
    raise exception 'charge identities are immutable' using errcode='42501';
end $$;
revoke execute on function online.lock_only() from public;
create trigger cw_charge_lock_only before update on online.cw_library_charge
    for each row execute function online.lock_only();
