alter table cw_run add column assessment boolean not null default false;

-- Labels are not in the model request. Votes refer to one immutable exam.
create table cw_skill_exam(
 id uuid primary key, project varchar(64) not null, release_id uuid not null references cw_release,
 path text not null, evaluator text not null, client text not null, auth_until timestamptz,
 run_id uuid unique not null references cw_run, labels jsonb not null,
 snapshot jsonb not null, sources jsonb not null, current_exam boolean not null default true,
 started_at timestamptz not null default clock_timestamp()
);
create unique index cw_skill_current on cw_skill_exam(project,release_id,path) where current_exam;
create table cw_skill_vote(
 exam uuid not null references cw_skill_exam, member text not null,
 client text not null, auth_until timestamptz, approve boolean not null,
 voted_at timestamptz not null default clock_timestamp(), primary key(exam,member)
);
alter table cw_skill_review add column exam uuid references cw_skill_exam;

create table cw_skill_feedback(
 run_id uuid primary key references cw_run, project varchar(64) not null, agent_key text not null,
 release_id uuid not null references cw_release, path text not null, reporter text not null,
 reason text not null check(reason in ('UNSAFE','WRONG_RESULT','IRRELEVANT')),
 state text not null default 'OPEN' check(state in ('OPEN','DISMISSED','CONFIRMED')),
 moderator text, created_at timestamptz not null default clock_timestamp(), resolved_at timestamptz
);
create index cw_skill_feedback_queue on cw_skill_feedback(project,agent_key,state,created_at);
create index cw_skill_feedback_open on cw_skill_feedback(project,release_id,path) where state='OPEN';
