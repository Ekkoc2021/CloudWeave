-- Question revisions are immutable. Permissions and visibility follow the creator's grant epoch.
create table cw_eval_suite(
    id uuid primary key, project text not null, client text not null, actor text not null,
    suite_key text not null, revision int not null check(revision>0),
    title text not null, questions jsonb not null, policy jsonb not null,
    created_at timestamptz not null default clock_timestamp(),
    unique(project,client,actor,suite_key,revision),
    unique(project,client,actor,id)
);
create index cw_eval_owned_suites on cw_eval_suite(project,client,actor,created_at desc);

create table cw_eval_job(
    id uuid primary key, project text not null, client text not null, actor text not null,
    auth_until timestamptz, idem text not null, request jsonb not null,
    suite_id uuid not null, title text not null, mode text not null check(mode in ('LIVE','REPLAY')),
    agent_key text, release_id uuid, judge_key text, judge_release_id uuid,
    priority int not null check(priority between 0 and 9),
    status text not null default 'QUEUED' check(status in ('QUEUED','RUNNING','FAILED','CANCELLED','COMPLETED')),
    done int not null default 0, total int not null check(total between 1 and 100),
    spent bigint not null default 0 check(spent>=0), error text,
    target_run uuid references cw_run(id), judge_run uuid references cw_run(id),
    created_at timestamptz not null default clock_timestamp(), finished_at timestamptz,
    next_at timestamptz not null default clock_timestamp(), generation bigint not null default 0,
    unique(project,client,actor,idem),
    foreign key(project,client,actor,suite_id) references cw_eval_suite(project,client,actor,id),
    check(done between 0 and total),
    check((mode='LIVE') = (agent_key is not null and release_id is not null)),
    check((judge_key is null)=(judge_release_id is null)),
    check(status <> 'COMPLETED' or done=total),
    check((finished_at is null)=(status in ('QUEUED','RUNNING')))
);
create index cw_eval_due on cw_eval_job(next_at,priority desc) where status in ('QUEUED','RUNNING');
create index cw_eval_owned_jobs on cw_eval_job(project,client,actor,created_at desc);
create index cw_eval_active on cw_eval_job(project) where status in ('QUEUED','RUNNING');

create table cw_eval_sample(
    job_id uuid not null references cw_eval_job(id), position int not null check(position between 0 and 99),
    question_id text not null, payload jsonb not null, target_run uuid references cw_run(id), judge_run uuid references cw_run(id),
    primary key(job_id,position), unique(job_id,question_id)
);
create table cw_eval_review(
    job_id uuid not null references cw_eval_job(id), baseline uuid not null references cw_eval_job(id),
    decision text not null check(decision in ('ACCEPT','REWORK')), note text not null,
    created_at timestamptz not null default clock_timestamp(),
    primary key(job_id,baseline), check(job_id<>baseline)
);
