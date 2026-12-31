-- Read metadata only. Use psql -X -qAt on a disposable, fully migrated database.
WITH t AS (
 SELECT c.oid id, c.relname n FROM pg_class c JOIN pg_namespace b ON b.oid=c.relnamespace
 WHERE b.nspname='public' and c.relkind='r' and c.relname like 'cw\_%'
)
SELECT json_object_agg(n,json_build_object(
'cols',(select json_agg(json_build_array(a.attname,format_type(a.atttypid,a.atttypmod),a.attnotnull,pg_get_expr(d.adbin,d.adrelid)) order by attnum)
 from pg_attribute a left join pg_attrdef d on d.adrelid=a.attrelid and d.adnum=a.attnum where a.attrelid=t.id and a.attnum>0 and not a.attisdropped),
'rules', (select json_agg(json_build_array(c.conname,pg_get_constraintdef(c.oid)) order by conname) from pg_constraint c where c.conrelid=t.id),
'indexes',(select json_agg(pg_get_indexdef(indexrelid) order by pg_get_indexdef(indexrelid)) from pg_index i where i.indrelid=t.id),
'triggers',(select json_agg(pg_get_triggerdef(oid) order by tgname) from pg_trigger g where g.tgrelid=t.id and not tgisinternal)
) ORDER BY n) FROM t;
