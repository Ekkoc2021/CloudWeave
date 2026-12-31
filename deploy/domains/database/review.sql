-- ConfiguredDraftApi saves the new approval policy before invalidating old tickets.
-- Studio cannot act as a reviewer or edit a claim. Tool and Runtime retain their
-- original state machines. V40 mirrors this status into the derived IAM inbox.
create or replace function tool.cutover_invalidate_ticket()
returns trigger language plpgsql security invoker set search_path=pg_catalog as $$
begin
    if current_user <> tg_argv[0] then
        return new;
    end if;
    if old.state not in ('PENDING','APPROVED')
        or old.expires_at <= statement_timestamp()
        or new.state is distinct from 'INVALIDATED'
        or new.version is distinct from old.version+1
        or (to_jsonb(old)-'state'-'version') is distinct from (to_jsonb(new)-'state'-'version')
        or not exists (
            select 1 from tool.cw_invocation_policy p
            where p.project=old.project and p.agent_key=old.agent_key and p.revision>old.revision
        ) then
        raise exception 'only stale active tickets can be invalidated by Studio' using errcode='42501';
    end if;
    return new;
end $$;
revoke execute on function tool.cutover_invalidate_ticket() from public;
drop trigger if exists cutover_ticket_policy on tool.cw_invocation;
create trigger cutover_ticket_policy before update on tool.cw_invocation
    for each row execute function tool.cutover_invalidate_ticket('@studio@');

-- Runtime detects an unsafe canary while holding the admission transaction.
-- It may trip but must never start, stop, modify the weight, or promote a candidate.
create or replace function studio.cutover_trip_only()
returns trigger language plpgsql security invoker set search_path=pg_catalog as $$
begin
    if current_user <> tg_argv[0] then
        return new;
    end if;
    if tg_table_name = 'cw_rollout' then
        if old.status = 'ACTIVE' and new.status = 'TRIPPED' and new.version = old.version + 1 then
            new.changed_at := clock_timestamp();
            return new;
        end if;
    elsif new.deployment_version = old.deployment_version + 1 and new.linear_release is false
        and exists (
            select 1 from studio.cw_rollout r
            where r.project=old.project and r.agent_key=old.agent_key
              and r.stable=old.active_id and r.status='TRIPPED'
              and r.xmin = pg_current_xact_id()::xid
        ) then
        return new;
    end if;
    raise exception 'runtime may only trip an active canary and invalidate its route' using errcode='42501';
end $$;
revoke execute on function studio.cutover_trip_only() from public;
drop trigger if exists cutover_trip on studio.cw_rollout;
create trigger cutover_trip before update on studio.cw_rollout
    for each row execute function studio.cutover_trip_only('@runtime@');
drop trigger if exists cutover_route on studio.cw_agent;
create trigger cutover_route before update of deployment_version,linear_release on studio.cw_agent
    for each row execute function studio.cutover_trip_only('@runtime@');
