-- Only the server can attach a LIVE job. Rebinding invalidates the last decision.
-- Suite and job visibility still follow the owning grant epoch.
create table cw_agent_regression (
    project text not null,
    agent_key text not null,
    revision bigint not null check (revision > 0),
    enabled boolean not null,
    client text not null,
    actor text not null,
    suite_id uuid,
    judge_key text,
    max_age_minutes int not null check (max_age_minutes between 5 and 1440),
    job_id uuid references cw_eval_job(id),
    baseline uuid,
    primary key (project, agent_key),
    foreign key (project, agent_key) references cw_agent(project, agent_key),
    foreign key (project, client, actor, suite_id) references cw_eval_suite(project, client, actor, id),
    foreign key (project, agent_key, baseline) references cw_release(project, agent_key, id),
    check (enabled = (suite_id is not null)),
    check (enabled or (judge_key is null and job_id is null and baseline is null)),
    check (judge_key is null or judge_key <> agent_key)
);

-- Used only when resolving an internal evaluation of an as-yet unpublished release.
create index cw_eval_pinned_target
    on cw_eval_job(project,client,actor,agent_key,release_id) where mode='LIVE';
