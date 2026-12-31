"""Print an isolated SQL benchmark. Pipe stdout to psql -XqAt -v ON_ERROR_STOP=1 in a disposable PG16 lab."""
from pathlib import Path
import re
import sys


def query(text, values):
    it = iter(values)
    return re.sub(r"\?", lambda _: next(it), text)


def main():
    root = Path(__file__).resolve().parents[1]
    source = (root/"cloudweave-common/transaction-bridge/src/main/java/io/cloudweave/knowledge/CandidateStore.java").read_text("utf8")
    old, new = re.findall(r'"""(.*?)"""', source, re.S)
    if "--rank-all" in sys.argv:
        new = """
select id,kb,document_key,title,locator,revision,content,0 vr,
 row_number() over(order by ts_rank_cd(keywords,q) desc,kb,document_key,length(locator),locator,id) lr
from cw_chunk cross join to_tsquery('simple',?) q
where project=? and active and jsonb_exists(?::jsonb,kb)
 and (? or jsonb_exists(?::jsonb,kb||'/'||document_key))
 and keywords @@ q and ts_rank_cd(keywords,q)>0
order by lr limit ?
"""
    print("""
begin;
set local statement_timeout='60s';
create temporary table cw_chunk as select * from public.cw_chunk with no data;
alter table cw_chunk add primary key(id);
insert into cw_chunk(id,project,kb,document_key,title,locator,content,revision,active,embedding,keywords)
select md5(i::text)::uuid,case when i%7=0 then 'other' else 'line' end,'manual',
 case when i%3=0 then 'private' else 'public' end,'title',i::text,repeat('x',300),1,i%11<>0,
 array_fill(0.01::real,array[1024])::vector,
 to_tsvector('simple',case when i%200=0 then 'fiber alpha' else 'fiber' end)
 from generate_series(1,24000) i;
create index cw_current on cw_chunk(project,kb,document_key) where active;
create index cw_terms on cw_chunk using gin(keywords) where active;
analyze cw_chunk;
create function pg_temp.measure(q text) returns jsonb language plpgsql as $func$
declare v jsonb;
begin
 execute 'explain (analyze,buffers,format json) '||q into v;
 return jsonb_build_object('ms',v->0->'Execution Time','hits',v->0->'Plan'->'Local Hit Blocks',
 'gin',position('cw_terms' in v::text)>0);
end $func$;
""")
    for word in ["alpha", "fiber"]:
        params = ["'"+word+"'", "'line'", """'["manual"]'""", "false", """'["manual/public"]'"""]
        prior = query(old, ["null", *params, "0.5", "20", "20"])
        current = query(new, [*params, "20"])
        print(f"""
do $check$
begin
 if exists(with a as ({prior}),b as ({current})
 (select * from a except all select id,kb,document_key,title,locator,revision,content,lr,vr from b)
 union all (select id,kb,document_key,title,locator,revision,content,lr,vr from b except all select * from a))
 then raise exception 'different IDs, content or ranks'; end if;
end $check$;
""")
        for i in range(12):
            for label, statement in [("old", prior),("new", current)][::1 if i%2==0 else -1]:
                print(f"select '{word}',{i},'{label}',pg_temp.measure($sql$"+statement+"$sql$);")
    print("rollback;")


if __name__ == "__main__":
    main()
