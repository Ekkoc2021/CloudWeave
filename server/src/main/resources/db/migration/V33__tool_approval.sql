-- One project/agent policy. Replacing it invalidates every outstanding grant.
create table cw_invocation_policy (
  project varchar(64) not null, agent_key varchar(64) not null,
  revision bigint not null check (revision > 0),
  rules jsonb not null, ttl_seconds int not null check (ttl_seconds between 60 and 86400),
  primary key (project,agent_key),
  foreign key (project,agent_key) references cw_agent(project,agent_key)
);

create table cw_invocation_policy_history (
  project varchar(64) not null, agent_key varchar(64) not null,
  revision bigint not null, rules jsonb not null, ttl_seconds int not null,
  changed_by varchar(128) not null, changed_at timestamptz not null default clock_timestamp(),
  primary key(project,agent_key,revision)
);

-- Never duplicate prompts, transport credentials or unrestricted argument JSON here.
create table cw_invocation (
  id uuid primary key, project varchar(64) not null, agent_key varchar(64) not null,
  release_id uuid not null, deployment_version bigint not null,
  client varchar(64) not null, requester varchar(128) not null,
  auth_until timestamptz, idem_key varchar(128) not null, input_hash char(64) not null,
  revision bigint not null, claims jsonb not null, required int not null check (required in (1,2)),
  state text not null default 'PENDING' check (state in ('PENDING','APPROVED','REJECTED','USED','INVALIDATED')),
  version bigint not null default 1, run_id uuid unique references cw_run(id) on delete cascade,
  created_at timestamptz not null default clock_timestamp(),
  expires_at timestamptz not null, purge_at timestamptz not null,
  check ((state='USED')=(run_id is not null)),
  unique(project,client,requester,agent_key,idem_key),
  foreign key(project,agent_key,release_id) references cw_release(project,agent_key,id)
);
create index cw_invocation_queue on cw_invocation(project,expires_at) where state='PENDING';
create index cw_invocation_recent on cw_invocation(project,created_at desc,id desc);
create index cw_invocation_purge on cw_invocation(purge_at);

create table cw_invocation_vote (
  id uuid not null references cw_invocation(id) on delete cascade,
  reviewer varchar(128) not null, client varchar(64) not null, auth_until timestamptz,
  owner boolean not null, action text not null check (action in ('APPROVE','REJECT')),
  reason varchar(300) not null, created_at timestamptz not null default clock_timestamp(),
  primary key(id,reviewer)
);

-- Durable fence. An uncertain transport outcome is not permission to retry a side effect.
create table cw_invocation_use (
  id uuid not null references cw_invocation(id) on delete cascade,
  tool varchar(64) not null, created_at timestamptz not null default clock_timestamp(),
  primary key(id,tool)
);
