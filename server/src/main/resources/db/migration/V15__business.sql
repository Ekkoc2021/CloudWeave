-- Null release preserves the reusable delegation contract for existing clients.
alter table cw_delegation add column task_release uuid, add column bound_run uuid;
alter table cw_delegation add constraint cw_delegation_binding check (bound_run is null or task_release is not null);
create unique index cw_task_once on cw_delegation(bound_run) where bound_run is not null;

-- Durable, bounded history lookup. Retain no second copy of the user's raw messages.
create index cw_memory_recent on cw_run(conversation_id,release_id,created_at desc,id desc)
 where status='completed' and forgotten_at is null;

-- Heat is operational metadata. It contains neither the search string nor user identity.
create table cw_heat (
 project varchar(64) not null,kb varchar(64) not null,
 enabled boolean not null,revision bigint not null,config jsonb not null,
 due_at timestamptz,refreshed_at timestamptz,
 primary key(project,kb),foreign key(project,kb) references cw_kb(project,kb)
);
create index cw_heat_due on cw_heat(due_at) where enabled;
create table cw_heat_hour (
 project varchar(64) not null,kb varchar(64) not null,source uuid not null references cw_chunk(id) on delete cascade,
 bucket timestamptz not null,hits bigint not null,
 primary key(project,kb,source,bucket),foreign key(project,kb) references cw_heat(project,kb)
);
create index cw_heat_age on cw_heat_hour(bucket);
create table cw_hot (
 project varchar(64) not null,kb varchar(64) not null,source uuid not null references cw_chunk(id) on delete cascade,
 hits bigint not null,preview text,
 primary key(project,kb,source),foreign key(project,kb) references cw_heat(project,kb)
);
create function cw_drop_heat() returns trigger language plpgsql as $$
begin
 delete from cw_hot where project=new.project and kb=new.kb and source=new.id;
 delete from cw_heat_hour where project=new.project and kb=new.kb and source=new.id;
 return new;
end $$;
create trigger cw_heat_erase after update of active on cw_chunk for each row
 when (old.active and not new.active) execute function cw_drop_heat();

-- The action ID is also the immutable downstream idempotency key.
create table cw_dispatch (
 id uuid primary key, project varchar(64) not null, flow_id uuid not null, node varchar(64) not null,
 ticket varchar(64) not null, expected bigint not null, destination text not null,
 reviewer varchar(128) not null, reviewer_client varchar(64) not null, reviewer_until timestamptz,
 state varchar(24) not null check(state in ('READY','SENDING','VERIFY','APPLIED','UNDO_READY','UNDOING','VERIFY_UNDO','COMPENSATED','BLOCKED','MANUAL')),
 approvals_at timestamptz not null default clock_timestamp(),
 valid_until timestamptz not null, due_at timestamptz not null default clock_timestamp(),
 version bigint not null default 1, checks int not null default 0,
 detail varchar(64), undo_by varchar(128), undo_client varchar(64), undo_until timestamptz, reason varchar(300),
 unique(flow_id,node),foreign key(flow_id,node) references cw_flow_effect(flow_id,node)
);
create index cw_dispatch_due on cw_dispatch(due_at) where state in ('READY','SENDING','VERIFY','UNDO_READY','UNDOING','VERIFY_UNDO');
create index cw_dispatch_project on cw_dispatch(project,approvals_at desc);
create unique index cw_dispatch_active on cw_dispatch(project,ticket,expected)
 where state not in ('BLOCKED','COMPENSATED');
