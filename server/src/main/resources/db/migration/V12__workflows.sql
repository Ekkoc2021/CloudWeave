-- An execution and its children live in the same database. A checkpoint never relies on a JVM cache.
create table cw_flow(
 id uuid primary key, project varchar(64) not null, client varchar(64) not null, actor varchar(64) not null,
 auth_until timestamptz, flow_key varchar(64) not null, revision bigint not null,
 idem varchar(128) not null, payload jsonb not null, cursor_key varchar(64) not null,
 status text not null check(status in ('READY','RUNNING','APPROVAL','PAUSED','COMPLETED','REJECTED','FAILED','CANCELLED','EXPIRED')),
 epoch bigint not null default 1, failure varchar(80), created_at timestamptz not null default clock_timestamp(),
 changed_at timestamptz not null default clock_timestamp(), due_at timestamptz not null, erased_at timestamptz,
 unique(project,client,actor,flow_key,idem),unique(id,project,client,actor)
);
create index cw_flow_mine on cw_flow(project,client,actor,created_at desc);
create index cw_flow_waiting on cw_flow(project,changed_at) where status='APPROVAL';
create index cw_flow_poll on cw_flow(changed_at) where status in ('READY','RUNNING','APPROVAL','PAUSED');
create table cw_flow_point(
 flow_id uuid references cw_flow(id), seq integer not null, node varchar(64) not null, kind text not null,
 branch text, content text, reviewer varchar(64), note text, created_at timestamptz not null default clock_timestamp(),
 primary key(flow_id,node), unique(flow_id,seq)
);
alter table cw_run add column flow_id uuid,add column flow_node varchar(64),add column flow_slot integer,
 add constraint cw_child_owner foreign key(flow_id,project,client,actor) references cw_flow(id,project,client,actor),
 add constraint cw_child_slot check((flow_id is null and flow_node is null and flow_slot is null)
 or (flow_id is not null and flow_node is not null and flow_slot is not null and flow_slot between 0 and 4));
create unique index cw_child_once on cw_run(flow_id,flow_node,flow_slot) where flow_id is not null;

create function cw_flow_visible(f uuid) returns boolean language sql stable as $$
 select f is null or not exists(select from cw_run r where r.flow_id=f and
   (r.forgotten_at is not null or not cw_live_sources(r.project,r.citations)
    or not cw_live_sources(r.project,r.context_sources)))
$$;
create function cw_flow_active(f uuid) returns boolean language sql stable as $$
 select f is null or (cw_flow_visible(f) and exists(
 select from cw_flow w join cw_resource m on m.project=w.project and m.kind='WORKFLOW' and m.resource_key=w.flow_key
 where w.id=f and w.status='RUNNING' and w.due_at>clock_timestamp() and m.enabled))
$$;
create table cw_flow_schedule(
 project varchar(64) not null, job_key varchar(64) not null, version bigint not null, enabled boolean not null,
 client varchar(64) not null, actor varchar(64) not null, auth_until timestamptz,
 flow_ref varchar(90) not null, cron_expr varchar(120) not null, payload jsonb not null,
 next_at timestamptz, last_run uuid references cw_flow(id), last_result varchar(64),
 primary key(project,job_key)
);
create index cw_flow_due on cw_flow_schedule(next_at) where enabled;
