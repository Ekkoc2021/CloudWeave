-- Each change creates a fresh access scope. Old sessions and conversations are never rebound.
create table cw_member (
    project varchar(64) not null,
    member varchar(64) not null,
    version bigint not null check (version > 0),
    scope_id uuid not null unique,
    profile jsonb not null,
    secret_hash varchar(64) unique,
    valid_until timestamptz,
    modified_at timestamptz not null default clock_timestamp(),
    primary key (project,member),
    check ((secret_hash is null) = (valid_until is null))
);
create unique index cw_enterprise_binding
    on cw_member(project,(profile->>'clientId'),(profile->>'subject'))
    where profile->>'channel'='ENTERPRISE';

create table cw_delegation (
    id uuid primary key,
    project varchar(64) not null,
    member varchar(64) not null,
    parent_scope uuid not null,
    rights jsonb not null,
    secret_hash varchar(64) not null unique,
    created_at timestamptz not null default clock_timestamp(),
    expires_at timestamptz not null,
    revoked_at timestamptz,
    foreign key (project,member) references cw_member(project,member)
);
create index cw_delegation_member on cw_delegation(project,member,created_at desc);
alter table cw_run add column auth_until timestamptz;
create index cw_active_member on cw_run(project,actor) where status in ('queued','running');
create index cw_access_audit on cw_audit(project,id desc) where action like 'access.%';
