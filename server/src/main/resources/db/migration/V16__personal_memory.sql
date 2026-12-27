-- Pin by reference. Only the user's original question is eligible. Never copy a model answer.
create table cw_personal_memory (
 id uuid primary key,
 project varchar(64) not null,client varchar(64) not null,actor varchar(64) not null,
 agent_key varchar(64) not null,release_id uuid not null,slot varchar(64) not null,
 kind text not null check(kind in ('PREFERENCE','EPISODE')),
 revision bigint not null check(revision>0),
 source_run uuid not null references cw_run(id) on delete cascade,
 expires_at timestamptz not null, changed_at timestamptz not null default clock_timestamp(),
 removed_at timestamptz,
 foreign key(project,agent_key,release_id) references cw_release(project,agent_key,id)
);
create unique index cw_memory_slot on cw_personal_memory(project,client,actor,agent_key,release_id,slot)
 where removed_at is null;
create index cw_memory_source on cw_personal_memory(source_run) where removed_at is null;
create index cw_memory_expiry on cw_personal_memory(expires_at) where removed_at is null;

-- A run has a flat list of document IDs and versioned personal references. No recursive lookup.
create or replace function cw_live_sources(p_project text, refs jsonb) returns boolean
language sql stable as $$
 select not exists(
   select from jsonb_array_elements(refs) e
   where case when e ? 'memoryId' then not exists (
      select from cw_personal_memory m join cw_run r on r.id=m.source_run
      where m.project=p_project and m.id=(e->>'memoryId')::uuid and m.revision=(e->>'revision')::bigint
      and m.removed_at is null and m.expires_at>statement_timestamp() and r.forgotten_at is null
   ) else not exists(
      select from cw_chunk c where c.project=p_project and c.active and c.id=(e->>'sourceId')::uuid
   ) end
 );
$$;
create function cw_unpin_forgotten() returns trigger language plpgsql as $$
begin
 update cw_personal_memory set removed_at=clock_timestamp() where source_run=new.id and removed_at is null;
 return new;
end $$;
create trigger cw_memory_forget after update of forgotten_at on cw_run for each row
 when (old.forgotten_at is null and new.forgotten_at is not null) execute function cw_unpin_forgotten();

-- Explicit operator decisions must survive client retries and service restarts.
create table cw_dispatch_decision(
 dispatch_id uuid not null references cw_dispatch(id), version bigint not null,
 actor varchar(128) not null, operation varchar(16) not null check(operation in ('COMPENSATE','VERIFY')),
 reason varchar(300) not null,created_at timestamptz not null default clock_timestamp(),
 primary key(dispatch_id,version)
);
