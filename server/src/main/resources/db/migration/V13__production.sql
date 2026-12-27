-- A rollout is tied to a stable release, a candidate and a generation; cohorts are durable.
create table cw_rollout(
 project varchar(64) not null,agent_key varchar(64) not null,version bigint not null,
 stable uuid not null,candidate uuid not null,trial uuid not null,
 percent int not null check(percent between 1 and 99),
 minimum int not null check(minimum between 1 and 10000),max_error int not null check(max_error between 1 and 100),
 status text not null check(status in ('ACTIVE','STOPPED','TRIPPED','PROMOTED','SUPERSEDED')),
 changed_at timestamptz not null default clock_timestamp(),
 primary key(project,agent_key),foreign key(project,agent_key,stable) references cw_release(project,agent_key,id),
 foreign key(project,agent_key,candidate) references cw_release(project,agent_key,id),check(stable<>candidate)
);
alter table cw_run add column trial uuid;
create index cw_run_trial on cw_run(trial,release_id,status) where trial is not null;
create table cw_tool_result(
 id uuid primary key, run_id uuid not null references cw_run(id),name varchar(64) not null,
 body text not null,expires timestamptz not null,unique(run_id,name)
);
create index cw_tool_result_ttl on cw_tool_result(expires);
create table cw_flow_effect(
 flow_id uuid not null references cw_flow(id),node varchar(64) not null,operation text not null,
 target text,revision bigint,body text,expires timestamptz,created_at timestamptz not null default clock_timestamp(),
 primary key(flow_id,node)
);
create index cw_flow_effect_ttl on cw_flow_effect(expires) where body is not null;
create function cw_drop_tool_results() returns trigger language plpgsql as $$
begin
 delete from cw_tool_result where run_id=new.id;
 return new;
end $$;
create trigger cw_tool_erase after update of forgotten_at on cw_run for each row
 when (new.forgotten_at is not null) execute function cw_drop_tool_results();
alter table cw_flow add column approval_until timestamptz;
