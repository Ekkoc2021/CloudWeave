-- Read-only cross-check. Run on an isolated test database after evaluation_check.py and evaluation_live.py.
begin transaction read only;
select status,mode,count(*) as batches,sum(done) as scored
from cw_eval_job group by status,mode order by status,mode;

-- Every following query must return zero rows.
select j.id from cw_eval_job j left join cw_eval_sample s on s.job_id=j.id
group by j.id having count(s.position)<>j.done
    or coalesce(max(s.position),-1)<>j.done-1
    or sum((s.payload->'trace'->>'costNano')::bigint)<>j.spent;

select id from cw_run where (idem_key like 'ev:%' or idem_key like 'ej:%')
and (assessment is not true or memory_eligible is not false or learning_path is not null);

select s.job_id,s.position from cw_eval_sample s join cw_eval_job j on s.job_id=j.id
join cw_eval_suite v on v.id=j.suite_id
left join cw_run r on s.target_run=r.id left join cw_run t on s.judge_run=t.id
where (v.questions->s.position->>'id') is distinct from s.question_id
   or (j.mode='REPLAY' and (r.id is not null or t.id is not null))
   or (j.mode='LIVE' and (
      (r.project,r.client,r.actor,r.agent_key,r.release_id) is distinct from
        (j.project,j.client,j.actor,j.agent_key,j.release_id)
      or s.payload->'trace'->>'answer'<>''
      or jsonb_array_length(s.payload->'trace'->'contexts')<>0
      or (t.id is not null and (t.project,t.client,t.actor,t.agent_key,t.release_id)
          is distinct from (j.project,j.client,j.actor,j.judge_key,j.judge_release_id))
      or (s.payload->'trace'->>'tokens')::bigint<>(select coalesce(sum(input_tokens::bigint+output_tokens),0)
            from cw_usage where run_id in (s.target_run,s.judge_run))
      or (s.payload->'trace'->>'costNano')::bigint<>(select coalesce(sum(cost_nano),0)
            from cw_usage where run_id in (s.target_run,s.judge_run))
   ));
rollback;
