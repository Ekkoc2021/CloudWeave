-- Catalog.stage inserts a snapshot first. RegressionGate.submit then enqueues a LIVE
-- job and attaches it to the rule, all within one local deployment transaction.
create or replace function studio.cutover_regression_candidate()
returns trigger language plpgsql security invoker set search_path=pg_catalog as $$
begin
    if current_user <> tg_argv[0] then
        return new;
    end if;
    if tg_when='BEFORE' then
        -- Reuse the lock acquired by DeploymentGuard.lock. A direct INSERT must
        -- serialize with draft saves too. The application owns the project lock.
        perform 1 from studio.cw_agent a
          where a.project=new.project and a.agent_key=new.agent_key
            and a.revision=new.revision and a.draft=new.spec
          for update;
        if not found then
            raise exception 'candidate must match the locked draft' using errcode='42501';
        end if;
        perform 1 from evaluation.cw_agent_regression r
          join evaluation.cw_eval_suite s
            on (s.project,s.client,s.actor,s.id)=(r.project,r.client,r.actor,r.suite_id)
          where r.project=new.project and r.agent_key=new.agent_key
            and r.enabled and r.actor=new.created_by
          for share of r;
        if not found then
            raise exception 'candidate requires an enabled rule and its owner' using errcode='42501';
        end if;
    elsif not exists (
        select 1 from evaluation.cw_agent_regression r
        join evaluation.cw_eval_job j
          on (j.project,j.client,j.actor,j.suite_id,j.id)
           = (r.project,r.client,r.actor,r.suite_id,r.job_id)
        where r.project=new.project and r.agent_key=new.agent_key
          and r.enabled and r.actor=new.created_by
          and j.mode='LIVE' and j.idem like 'gate-%'
          and j.agent_key=new.agent_key and j.release_id=new.id
          and j.judge_key is not distinct from r.judge_key
    ) then
        raise exception 'candidate requires a matching LIVE regression job' using errcode='42501';
    end if;
    return new;
end $$;
revoke execute on function studio.cutover_regression_candidate() from public;

drop trigger if exists cutover_candidate_draft on studio.cw_release;
create trigger cutover_candidate_draft before insert on studio.cw_release
    for each row execute function studio.cutover_regression_candidate('@evaluation@');
drop trigger if exists cutover_candidate_job on studio.cw_release;
create constraint trigger cutover_candidate_job after insert on studio.cw_release
    deferrable initially deferred
    for each row execute function studio.cutover_regression_candidate('@evaluation@');
