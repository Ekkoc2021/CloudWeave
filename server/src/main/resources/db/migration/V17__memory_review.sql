-- NULL means no periodic review. The absolute retention bound never moves.
alter table cw_personal_memory add column review_at timestamptz;
-- A paused or overdue entry must also stop earlier runs, event replay and descendants.
create or replace function cw_live_sources(p_project text, refs jsonb) returns boolean
language sql stable as $$
 select not exists(
   select from jsonb_array_elements(refs) e
   where case when e ? 'memoryId' then not exists (
      select from cw_personal_memory m join cw_run r on r.id=m.source_run
      where m.project=p_project and m.id=(e->>'memoryId')::uuid and m.revision=(e->>'revision')::bigint
      and (m.review_at is null or m.review_at>statement_timestamp())
      and m.removed_at is null and m.expires_at>statement_timestamp() and r.forgotten_at is null
   ) else not exists(
      select from cw_chunk c where c.project=p_project and c.active and c.id=(e->>'sourceId')::uuid
   ) end
 );
$$;
