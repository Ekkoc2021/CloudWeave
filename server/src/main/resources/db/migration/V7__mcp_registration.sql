-- A retired tool name remains reserved. Rebinding it could resurrect old releases and object grants.
create table cw_mcp_registration (
 project varchar(64) not null,
 alias varchar(64) not null,
 status varchar(16) not null check(status in ('PENDING','APPROVED','REJECTED','REVOKED')),
 config jsonb not null,
 contract jsonb not null,
 endpoint text not null,
 parameter varchar(48) not null,
 submitted_by varchar(64) not null,
 created_at timestamptz not null default clock_timestamp(),
 primary key(project,alias)
);
create table cw_mcp_decision (
 project varchar(64) not null,
 alias varchar(64) not null,
 status varchar(16) not null check(status in ('APPROVED','REJECTED','REVOKED')),
 decided_by varchar(64) not null,
 reason varchar(300) not null,
 decided_at timestamptz not null default clock_timestamp(),
 primary key(project,alias,status),
 foreign key(project,alias) references cw_mcp_registration(project,alias)
);
create index cw_mcp_active on cw_mcp_registration(project,alias) where status='APPROVED';
