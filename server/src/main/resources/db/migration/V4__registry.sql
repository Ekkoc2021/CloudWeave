-- Immutable project-local resources. Only the head carries the emergency stop switch.
create table cw_resource (
    project varchar(64) not null,
    kind varchar(20) not null,
    resource_key varchar(64) not null,
    revision bigint not null check (revision>0),
    enabled boolean not null,
    primary key (project,kind,resource_key)
);
create table cw_resource_version (
    project varchar(64) not null,
    kind varchar(20) not null,
    resource_key varchar(64) not null,
    revision bigint not null,
    config jsonb not null,
    created_at timestamptz not null default clock_timestamp(),
    created_by varchar(64) not null,
    primary key (project,kind,resource_key,revision),
    foreign key (project,kind,resource_key) references cw_resource
);
alter table cw_kb add column embedding_ref varchar(86);
