-- Each domain has a private database. An accidental connection to the other one must fail at startup.
create table cw_reservation_owner (
    singleton boolean primary key default true check (singleton),
    domain text not null check (domain in ('runtime', 'model'))
);

-- Serialize only admissions and cancellations for the same project. Locks never span an RPC.
create table cw_reservation_pool (
    project varchar(64) primary key
);

-- The first model turn is the one reservable batch per run. Rejected XIDs keep their own tombstones.
create table cw_reservation (
    project varchar(64) not null references cw_reservation_pool(project),
    run_id uuid not null,
    xid varchar(256) not null,
    branch_id bigint not null check (branch_id > 0),
    units bigint not null check (units >= 0),
    tokens bigint not null check (tokens >= 0),
    state text not null check (state in ('HELD', 'CONFIRMED', 'READY', 'CANCELLED', 'RELEASED')),
    release_requested boolean not null default false,
    created_at timestamptz not null default clock_timestamp(),
    changed_at timestamptz not null default clock_timestamp(),
    checked_at timestamptz not null default clock_timestamp(),
    primary key (project, run_id, xid),
    check (state = 'CANCELLED' or (units > 0 and tokens > 0))
);

create unique index cw_reservation_winner on cw_reservation(project, run_id)
    where state <> 'CANCELLED';
create index cw_reservation_active on cw_reservation(project) include (units)
    where state in ('HELD', 'CONFIRMED', 'READY');
create index cw_reservation_recovery on cw_reservation(checked_at)
    where state in ('CONFIRMED', 'READY');
