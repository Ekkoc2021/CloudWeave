-- One read-only snapshot. Print only check names and counts.
-- An empty denominator is not coverage. Every error must return zero.
with recent as (
    select date_trunc('second', transaction_timestamp() - interval '90 seconds') as cutoff
),
expected_buckets as (
    select project, 'requests' as metric, date_trunc('second', created_at) as bucket, count(*) as amount
    from runtime.cw_admission, recent where decision='ALLOW' and created_at >= cutoff
    group by project,3
    union all
    select project, 'tokens', date_trunc('second', created_at), sum(input_tokens::bigint+output_tokens)
    from model.cw_usage, recent where created_at >= cutoff
    group by project,3
),
charges as (
    select project, (created_at at time zone 'UTC')::date as day, sum(cost_nano) as total
    from model.cw_usage group by project,2
)
select 'seen.projects',count(*) from iam.cw_space_project
union all select 'seen.members',count(*) from iam.cw_member
union all select 'seen.agents',count(*) from studio.cw_agent
union all select 'seen.active_releases',count(*) from studio.cw_agent where active_id is not null
union all select 'seen.runs',count(*) from runtime.cw_run
union all select 'seen.events',count(*) from runtime.cw_event
union all select 'seen.flows',count(*) from runtime.cw_flow
union all select 'seen.admissions',count(*) from runtime.cw_admission
union all select 'seen.usage',count(*) from model.cw_usage
union all select 'seen.documents',count(*) from knowledge.cw_ingest
union all select 'seen.live_chunks',count(*) from knowledge.cw_chunk where active
union all select 'seen.mcp',count(*) from tool.cw_mcp_registration
union all select 'seen.invocations',count(*) from tool.cw_invocation
union all select 'seen.consumed',count(*) from tool.cw_invocation_use
union all select 'seen.inbox_tasks',count(*) from iam.cw_inbox_task
union all select 'seen.eval_jobs',count(*) from evaluation.cw_eval_job
union all select 'seen.eval_samples',count(*) from evaluation.cw_eval_sample
union all select 'seen.job_outbox',count(*) from runtime.cw_job_outbox
union all select 'seen.dead_jobs',count(*) from runtime.cw_job_outbox where dead_at is not null
union all select 'seen.audit',count(*) from iam.cw_audit
union all select 'seen.resources.' || kind,count(*) from studio.cw_resource group by kind
union all select 'error.resource_head',count(*) from studio.cw_resource h
    left join studio.cw_resource_version v using(project,kind,resource_key,revision)
    where v.project is null
union all select 'error.missing_cache_epoch',count(*) from studio.cw_resource h
    left join studio.cw_cache_revision c using(project) where c.epoch is null
union all select 'error.agent_release',count(*) from studio.cw_agent a
    left join studio.cw_release r on r.id=a.active_id and r.project=a.project and r.agent_key=a.agent_key
    where a.active_id is not null and r.id is null
union all select 'error.run_release',count(*) from runtime.cw_run u
    left join studio.cw_release r on r.id=u.release_id and r.project=u.project and r.agent_key=u.agent_key
    where r.id is null
union all select 'error.usage_project',count(*) from model.cw_usage u
    join runtime.cw_run r on r.id=u.run_id where r.project<>u.project
union all select 'error.daily_cost',count(*) from charges c full join model.cw_daily_cost d using(project,day)
    where coalesce(c.total,0)<>coalesce(d.cost_nano,0)
union all select 'error.recent_quota',count(*) from expected_buckets e
    full join (select * from model.cw_quota_second,recent where bucket>=cutoff) q using(project,metric,bucket)
    where coalesce(e.amount,0)<>coalesce(q.amount,0)
union all select 'error.invocation_run',count(*) from tool.cw_invocation i
    left join runtime.cw_run r on r.id=i.run_id
    where i.state='USED' and (r.id is null or (r.project,r.agent_key,r.release_id)<>(i.project,i.agent_key,i.release_id))
union all select 'error.invocation_quorum',count(*) from tool.cw_invocation i
    where i.state in ('APPROVED','USED') and
      (select count(*) from tool.cw_invocation_vote v where v.id=i.id and action='APPROVE')<i.required
union all select 'error.invocation_inbox',count(*) from tool.cw_invocation i
    left join iam.cw_inbox_task t on t.project=i.project and t.ref='TOOL:'||i.id
    where t.state is distinct from i.state
union all select 'error.mcp_inbox',count(*) from tool.cw_mcp_registration m
    left join iam.cw_inbox_task t on t.project=m.project and t.ref='MCP:'||m.alias
    where t.state is distinct from m.status
union all select 'error.flow_inbox',count(*) from runtime.cw_flow f
    left join iam.cw_inbox_task t on t.project=f.project and t.ref='FLOW:'||f.id
    where f.erased_at is null and f.status='APPROVAL' and t.state is distinct from 'PENDING'
union all select 'error.eval_complete',count(*) from evaluation.cw_eval_job j
    where j.status='COMPLETED' and (j.done<>j.total or
        j.total<>(select count(*) from evaluation.cw_eval_sample s where s.job_id=j.id))
union all select 'error.eval_sample_project',count(*) from evaluation.cw_eval_sample s
    join evaluation.cw_eval_job j on j.id=s.job_id
    join runtime.cw_run r on r.id in (s.target_run,s.judge_run)
    where r.project<>j.project
union all select 'error.outbox_job',count(*) from runtime.cw_job_outbox o
    where (o.kind='EVAL' and not exists(select from evaluation.cw_eval_job j where j.id=o.id))
       or (o.kind='INGEST' and not exists(select from knowledge.cw_ingest j where j.id=o.id))
order by 1
