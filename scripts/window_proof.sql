-- Immediately after a dedicated load run, verify its most recent minute before pruning.
-- No names, input text or bearer credentials are returned.
begin transaction isolation level repeatable read read only;
with edges as (
    select project,max(created_at)-interval '60 seconds' as cutoff
    from cw_admission where decision='ALLOW' group by project
), detail as (
    select project,'requests' as metric,date_trunc('second',created_at) as bucket,count(*) as amount
    from cw_admission join edges using(project)
    where created_at>=date_trunc('second',cutoff) and decision='ALLOW' group by 1,3
    union all
    select project,'tokens',date_trunc('second',created_at),sum(input_tokens::bigint+output_tokens)
    from cw_usage join edges using(project)
    where created_at>=date_trunc('second',cutoff) group by 1,3
), summary as (
    select project,metric,bucket,amount from cw_quota_second join edges using(project)
    where bucket>=date_trunc('second',cutoff)
), differences as (
    select project,bucket,metric from detail full join summary using(project,bucket,metric)
    where coalesce(detail.amount,0)<>coalesce(summary.amount,0)
), checks as (
    select project, cutoff,
        cw_quota_window(project,'requests',cutoff) rpm,
        (select count(*) from cw_admission a where a.project=e.project and decision='ALLOW'
            and created_at>e.cutoff) rpm_detail,
        cw_quota_window(project,'tokens',cutoff) tpm,
        (select coalesce(sum(input_tokens::bigint+output_tokens),0) from cw_usage u
            where u.project=e.project and created_at>e.cutoff) tpm_detail
    from edges e
)
select json_build_object('projects',count(*),'rpm',sum(rpm),'rpmDetail',sum(rpm_detail),
    'tpm',sum(tpm),'tpmDetail',sum(tpm_detail),
    'mismatchedProjects',count(*)filter(where rpm<>rpm_detail or tpm<>tpm_detail),
    'badBuckets',(select count(*) from differences),
    'buckets',(select count(*) from detail))
from checks;
commit;
