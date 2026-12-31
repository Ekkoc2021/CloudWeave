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
