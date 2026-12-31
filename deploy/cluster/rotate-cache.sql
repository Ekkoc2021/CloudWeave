-- psql -v project=line-a -f rotate-cache.sql. All writers must share the same primary.
\set ON_ERROR_STOP on
begin;
insert into cw_cache_revision(project) values (:'project')
on conflict(project) do update set epoch=excluded.epoch, changed_at=excluded.changed_at
returning project, epoch, changed_at;
commit;
