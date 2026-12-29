-- A draft revision identifies content. A deployment version identifies routing state,
-- including a return to the same release after a rollback (the ABA case).
alter table cw_agent add column deployment_version bigint not null default 0,
                     add column linear_release boolean not null default true;

create table cw_deployment (
    project varchar(64) not null,
    agent_key varchar(64) not null,
    version bigint not null,
    release_id uuid not null,
    operation text not null,
    actor varchar(128) not null,
    evidence jsonb,
    created_at timestamptz not null default clock_timestamp(),
    primary key (project, agent_key, version),
    foreign key (project, agent_key, release_id) references cw_release(project, agent_key, id)
);
create index cw_deployment_release on cw_deployment(release_id);

-- A staged release is not necessarily a rollback target. Import only proven live
-- transitions. Also protect projects with pruned audit history by seeding their pointer.
insert into cw_deployment(project,agent_key,version,release_id,operation,actor,created_at)
select r.project,r.agent_key,row_number() over(partition by r.project,r.agent_key order by e.id),
       r.id,e.action,e.actor,e.created_at
from cw_audit e join cw_release r
  on e.project=r.project and e.target=r.agent_key||'/'||r.id::text
where e.action in ('agent.published','agent.rollback');

insert into cw_deployment(project,agent_key,version,release_id,operation,actor)
select a.project,a.agent_key,coalesce(last.version,0)+1,a.active_id,'agent.migrated','migration'
from cw_agent a left join lateral (
    select version,release_id from cw_deployment d
    where d.project=a.project and d.agent_key=a.agent_key order by version desc limit 1
) last on true
where a.active_id is not null and a.active_id is distinct from last.release_id;

update cw_agent a set
    deployment_version=coalesce((select max(version) from cw_deployment d
                                where d.project=a.project and d.agent_key=a.agent_key),0),
    linear_release=not exists(select from cw_rollout t where t.project=a.project and t.agent_key=a.agent_key)
        and not exists(select from cw_deployment d where d.project=a.project and d.agent_key=a.agent_key
                       and d.operation in ('agent.rollback','agent.migrated'));
