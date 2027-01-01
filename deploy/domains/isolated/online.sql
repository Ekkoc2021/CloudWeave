-- Hot tables are moved, not duplicated. Only the deployment principal owns the activation marker.
create table online.cw_online_owner (
    singleton boolean primary key default true check (singleton),
    source_db text not null,
    phase text not null check (phase in ('PREPARED','ACTIVE','RETURNING','RETURNED')),
    active boolean generated always as (phase='ACTIVE') stored
);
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

-- The outbox lives with the event deletion. A failed erasure rolls back both changes.
-- Several archived deltas in one run produce a single idempotent cleanup request.
create table if not exists cw_online_guard.cw_event_erasure (run_id uuid primary key);
create or replace function cw_online_guard.enqueue_erasure() returns trigger
language plpgsql security definer set search_path = pg_catalog as $$
begin
    insert into cw_online_guard.cw_event_erasure(run_id) values(old.run_id)
        on conflict (run_id) do nothing;
    return old;
end $$;
revoke execute on function cw_online_guard.enqueue_erasure() from public;
-- Include unmarked deltas. A failed source commit may have left an unreferenced Online body.
create or replace trigger cutover_online_erase after delete on runtime.cw_event
    for each row when (old.kind='answer.delta')
    execute function cw_online_guard.enqueue_erasure();
create index if not exists cutover_online_pending on runtime.cw_event(run_id,seq)
    where kind='answer.delta' and not jsonb_exists(data,'_cw_online_v1');

-- The runtime login keeps its existing INSERT/SELECT/DELETE rights. No generic event UPDATE grant.
create or replace function cw_online_guard.archive_event(p_run uuid, p_seq integer, p_original jsonb)
returns boolean language plpgsql security definer set search_path = pg_catalog as $$
begin
    perform 1 from runtime.cw_run r
     where r.id=p_run and r.status in ('completed','failed','cancelled') and r.forgotten_at is null
       for update;
    if not found then return false; end if;
    update runtime.cw_event e set data='{"_cw_online_v1":true}'::jsonb
     where e.run_id=p_run and e.seq=p_seq and e.kind='answer.delta'
       and e.data=p_original and jsonb_typeof(e.data)='object' and not jsonb_exists(e.data,'_cw_online_v1');
    return found;
end $$;
revoke execute on function cw_online_guard.archive_event(uuid,integer,jsonb) from public;
