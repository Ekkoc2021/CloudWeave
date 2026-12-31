-- Serialize the handoff with a durable write fence in the original database.
-- Even INSERT ... ON CONFLICT DO NOTHING must fail so stale service versions stop.
create schema if not exists cw_online_guard;
create or replace function cw_online_guard.reject_write() returns trigger
language plpgsql set search_path = pg_catalog as $$
begin
    raise exception 'Online store owns this operation' using errcode = '55000';
end $$;
revoke execute on function cw_online_guard.reject_write() from public;
create or replace trigger cutover_online_frozen before insert or update or delete or truncate on model.cw_breaker
    for each statement execute function cw_online_guard.reject_write();
create or replace trigger cutover_online_frozen before insert or update or delete or truncate on knowledge.cw_library_charge
    for each statement execute function cw_online_guard.reject_write();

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
