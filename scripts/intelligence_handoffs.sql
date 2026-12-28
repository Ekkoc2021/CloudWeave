-- Isolated regression DB, after all checks stop. No raw identifiers or payloads in the output.
begin transaction isolation level repeatable read read only;
with receipts as (
    select run_id as parent, (data->>'childRunId')::uuid as child,
           (data->>'releaseId')::uuid as release, data->>'agentKey' as target
    from cw_event where kind='agent.dispatched'
), spawned as (
    select * from cw_run where idem_key like 'agent:%'
), related as (
    select p.id as parent, c.id as child, c.status, p.flow_id,
           (p.project,p.client,p.actor) is distinct from (c.project,c.client,c.actor) as wrong_subject,
           c.release_id is distinct from receipt.release or c.agent_key is distinct from receipt.target as wrong_release,
           c.request->'inputs' ? 'internal' as excess, p.conversation_id=c.conversation_id as shared_history
    from spawned c full join receipts receipt on receipt.child=c.id
    left join cw_run p on p.id=receipt.parent and c.idem_key='agent:'||p.id::text
)
select row_to_json(summary) from (
    select count(*) as total, count(distinct parent) as distinct_parents, count(distinct child) as distinct_children,
           count(*) filter(where parent is null or child is null) as orphan,
           count(*) filter(where wrong_subject or wrong_release or excess or shared_history) as drift,
           count(*) filter(where flow_id is not null) as workflow_parents,
           count(*) filter(where status='completed') as completed
    from related
) summary;
commit;
