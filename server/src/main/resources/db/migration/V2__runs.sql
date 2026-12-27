create table cw_conversation(
    id uuid primary key,
    project varchar(64) not null,
    client varchar(64) not null,
    actor varchar(64) not null,
    agent_key varchar(64) not null,
    unique(id,project,client,actor,agent_key),
    foreign key(project,agent_key) references cw_agent(project,agent_key)
);

create table cw_run(
    id uuid primary key,
    project varchar(64) not null,
    client varchar(64) not null,
    actor varchar(64) not null,
    agent_key varchar(64) not null,
    conversation_id uuid not null,
    release_id uuid not null,
    idem_key varchar(128) not null,
    request jsonb not null,
    status text not null check (status in ('queued','running','completed','cancelled','failed')),
    created_at timestamptz not null default clock_timestamp(),
    started_at timestamptz,
    due_at timestamptz not null,
    answer text,
    citations jsonb not null default '[]',
    error jsonb,
    seq integer not null default 0,
    unique(project,client,actor,agent_key,idem_key),
    foreign key(conversation_id,project,client,actor,agent_key)
        references cw_conversation(id,project,client,actor,agent_key),
    foreign key(project,agent_key,release_id) references cw_release(project,agent_key,id)
);
create unique index cw_one_turn on cw_run(conversation_id) where status in ('queued','running');
create index cw_queue on cw_run(created_at) where status='queued';
create index cw_active on cw_run(project,due_at) where status in ('queued','running');
create index cw_history on cw_run(conversation_id,release_id,created_at desc) where status='completed';

create table cw_event(
    run_id uuid references cw_run(id) on delete cascade,
    seq integer not null,
    kind varchar(40) not null,
    data jsonb not null,
    primary key(run_id,seq)
);
