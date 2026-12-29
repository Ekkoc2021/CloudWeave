-- A ballot contains opaque tickets and scores only. Questions and answers stay in the immutable source.
create table cw_eval_blind (
    id uuid primary key, project text not null, client text not null, actor text not null,
    job_id uuid not null references cw_eval_job(id), policy jsonb not null,
    state text not null check(state in ('OPEN','ARBITRATION','CLOSED','CANCELLED')),
    created_at timestamptz not null default clock_timestamp(),
    unique(project,id)
);
create unique index cw_eval_blind_once on cw_eval_blind(job_id) where state <> 'CANCELLED';
create index cw_eval_blind_owner on cw_eval_blind(project,client,actor,created_at desc);
create table cw_eval_ballot (
    campaign uuid not null, project text not null, client text not null, actor text not null,
    slot integer not null check(slot between 0 and 2),
    tickets jsonb not null, scores jsonb, submitted_at timestamptz,
    foreign key(project,campaign) references cw_eval_blind(project,id),
    primary key(campaign,slot), unique(campaign,actor),
    check((scores is null) = (submitted_at is null))
);
create index cw_eval_ballot_member on cw_eval_ballot(project,client,actor,campaign);
