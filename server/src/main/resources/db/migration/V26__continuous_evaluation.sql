-- No bearer tokens or prompts. Grant identifiers are re-resolved on each dispatch.
create table cw_eval_plan (
    id uuid primary key, project text not null, client text not null, actor text not null,
    auth_until timestamptz, reviewer text, reviewer_client text, reviewer_until timestamptz,
    baseline uuid not null references cw_eval_job(id), spec jsonb not null,
    state text not null check(state in ('PENDING','ACTIVE','STOPPED','ALERT','DONE')),
    slot integer not null default 0, launched integer not null default 0,
    tokens bigint not null default 0, reserved bigint not null check(reserved>0),
    last_job uuid references cw_eval_job(id), running boolean not null default false,
    notice text, due timestamptz, created_at timestamptz not null default clock_timestamp(),
    check(reviewer is null or reviewer <> actor),
    check(state <> 'ACTIVE' or (reviewer is not null and due is not null)),
    check(launched<=slot and slot between 0 and 96 and tokens>=0)
);
create index cw_eval_plan_queue on cw_eval_plan(due,id) where state='ACTIVE';
create index cw_eval_plan_recent on cw_eval_plan(project,created_at desc,id);
create unique index cw_eval_plan_open on cw_eval_plan(baseline) where state in ('ACTIVE','PENDING');
