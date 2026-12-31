-- Cache generations are committed in the same transaction as the source change.
-- Never reuse a number after a rollback, a failed publish or an older snapshot restore.
create table cw_cache_revision (
    project varchar(64) primary key,
    epoch uuid not null default gen_random_uuid(),
    changed_at timestamptz not null default clock_timestamp()
);

create function cw_touch_cache() returns trigger language plpgsql as $$
declare
    scope varchar(64);
begin
    scope := case when TG_OP = 'DELETE' then OLD.project else NEW.project end;
    insert into cw_cache_revision(project) values (scope)
    on conflict(project) do update set epoch=excluded.epoch, changed_at=excluded.changed_at;
    return null;
end;
$$;

create trigger cw_cache_resource after insert or update or delete on cw_resource
    for each row execute function cw_touch_cache();
create trigger cw_cache_active after update of active_id on cw_agent
    for each row when (old.active_id is distinct from new.active_id)
    execute function cw_touch_cache();

-- Include pre-existing projects on upgrade. Never reuse an epoch created by another transaction.
insert into cw_cache_revision(project)
select project from cw_resource union select project from cw_agent
on conflict do nothing;
