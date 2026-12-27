create table cw_agent (
    project varchar(64) not null,
    agent_key varchar(64) not null,
    draft jsonb not null,
    revision bigint not null,
    active_id uuid,
    primary key(project,agent_key)
);

create table cw_release (
    id uuid primary key,
    project varchar(64) not null,
    agent_key varchar(64) not null,
    revision bigint not null,
    spec jsonb not null,
    created_at timestamptz not null default now(),
    created_by varchar(128) not null,
    unique(project,agent_key,revision),
    unique(project,agent_key,id),
    foreign key(project,agent_key) references cw_agent(project,agent_key)
);
alter table cw_agent add foreign key(project,agent_key,active_id) references cw_release(project,agent_key,id);

create table cw_audit (
    id bigint generated always as identity primary key,
    project varchar(64) not null,
    client varchar(64) not null,
    actor varchar(128) not null,
    action varchar(64) not null,
    target varchar(160) not null,
    created_at timestamptz not null default now()
);
create index cw_audit_by_project on cw_audit(project,id desc);
