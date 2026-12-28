-- Populated only for opted-in releases. A tool identifier cannot contain a comma.
alter table cw_run add column learning_path text;
create index cw_learning_evidence on cw_run(project,agent_key,release_id,finished_at desc)
    where learning_path is not null and forgotten_at is null;
create table cw_skill_review (
    project varchar(64) not null,
    release_id uuid not null references cw_release(id),
    path text not null,
    state text not null check (state in ('APPROVED','REJECTED','PUBLISHED')),
    reviewer text not null,
    reviewed_skill jsonb not null,
    samples int not null,
    reviewed_at timestamptz not null default clock_timestamp(),
    published_ref text,
    primary key(project,release_id,path),
    check((state='PUBLISHED')=(published_ref is not null))
);
alter table cw_hot add column summary text;
alter table cw_hot add column source_revision bigint;
