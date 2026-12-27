-- Aggregate retrieval and index input reservations across replicas. No raw input.
create table cw_library_charge (
    id bigint generated always as identity primary key,
    project varchar(64) not null,
    kb varchar(64) not null,
    searched boolean not null,
    tokens int not null check(tokens>=0),
    charged_at timestamptz not null default statement_timestamp()
);
create index cw_library_window on cw_library_charge(project,kb,charged_at);
create index cw_library_expiry on cw_library_charge(charged_at);

-- Preserve the application selected on the first successful automatic admission.
create table cw_gateway_choice (
    project varchar(64) not null,
    client varchar(64) not null,
    actor varchar(128) not null,
    idem_key varchar(128) not null,
    run_id uuid not null references cw_run(id) on delete cascade,
    primary key(project,client,actor,idem_key)
);
