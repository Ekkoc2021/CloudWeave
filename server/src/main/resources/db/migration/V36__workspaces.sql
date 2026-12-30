-- The existing data plane keys every resource by project. It must remain globally unique.
-- No cascading changes to API credentials, grants, releases or historical approval records.
create table cw_space_tenant (
    tenant varchar(64) primary key,
    name varchar(100) not null,
    enabled boolean not null,
    version bigint not null default 1 check (version > 0)
);
create table cw_space_project (
    project varchar(64) primary key,
    tenant varchar(64) not null references cw_space_tenant(tenant),
    name varchar(100) not null,
    enabled boolean not null,
    version bigint not null default 1 check (version > 0)
);
create index cw_space_by_tenant on cw_space_project(tenant, project);

-- Preserve pre-existing project boundaries; deployment-only projects are added at startup.
insert into cw_space_tenant(tenant, name, enabled)
select 'legacy', '原有项目', true
where exists (select 1 from cw_agent) or exists (select 1 from cw_member)
   or exists (select 1 from cw_chunk) or exists (select 1 from cw_audit);

insert into cw_space_project(project, tenant, name, enabled)
select project, 'legacy', project, true from (
    select project from cw_agent union select project from cw_member
    union select project from cw_chunk union select project from cw_audit
) old_projects;

-- Departments organize directory entries. They confer no rights and are never tenant IDs.
create table cw_department (
    department varchar(64) primary key,
    name varchar(100) not null,
    parent varchar(64) references cw_department(department),
    version bigint not null default 1 check (version > 0),
    check (department <> parent)
);
create unique index cw_department_siblings on cw_department(coalesce(parent,''), name);
alter table cw_account add constraint cw_account_department
    foreign key (department) references cw_department(department);

create table cw_space_role (
    project varchar(64) not null references cw_space_project(project),
    role_key varchar(64) not null check (role_key ~ '^[a-z][a-z0-9._-]{0,63}$'),
    name varchar(100) not null,
    base_role varchar(16) not null check (base_role in ('ADMIN','DEVELOPER','VIEWER')),
    rights jsonb not null,
    max_in_flight int not null check (max_in_flight between 1 and 1000),
    version bigint not null default 1 check (version > 0),
    primary key (project, role_key)
);

create table cw_space_grant (
    project varchar(64) not null references cw_space_project(project),
    username varchar(48) not null references cw_account(username),
    role_key varchar(64) not null,
    -- Built-ins have no SQL definition. Other roles must exist in this exact project.
    custom_key varchar(64) generated always as (
        case when role_key not in ('OWNER','ADMIN','DEVELOPER','VIEWER') then role_key end
    ) stored,
    enabled boolean not null,
    version bigint not null default 1 check (version > 0),
    primary key (project, username),
    foreign key (project,custom_key) references cw_space_role(project,role_key)
);
create index cw_space_grants_by_user on cw_space_grant(username, project) where enabled;
create index cw_space_grants_by_role on cw_space_grant(project,custom_key) where custom_key is not null;
