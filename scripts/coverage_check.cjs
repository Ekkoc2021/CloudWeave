// Offline only. Install yaml 2.x locally and point CW_KNOWLEDGE at the reference tree if needed.
const yaml=require('yaml');
const fs=require('node:fs'),path=require('node:path'),assert=require('node:assert/strict');
const root=path.resolve(__dirname,'..'),ref=process.env.CW_KNOWLEDGE||path.join(root,'docs/references/knowledge');
const html=fs.readFileSync(path.join(root,'docs/guide.html'),'utf8');
const keys=new Set();
const gather=(obj,prefix='')=>{
 if(Array.isArray(obj)&&typeof obj[0]==='object')for (const el of obj)gather(el,prefix+'[]');
 else if(obj&&typeof obj==='object'&&!Array.isArray(obj))for(const [k,v] of Object.entries(obj))gather(v,(prefix?prefix+'.':'')+k);
 else keys.add(prefix);
}
const articles=fs.readdirSync(ref,{recursive:true}).filter(f=>/第-\d+-章-.*\.md$/.test(f));
assert.equal(articles.length,11);
for(const f of articles){
 const txt=fs.readFileSync(path.join(ref,f),'utf8');
 const sec=txt.split(/\n### [0-9.]+ 声明式配置/)[1];
 const block=sec.split('\x60\x60\x60yaml')[1].split('\x60\x60\x60')[0];
 gather(yaml.parse(block));
}
const table=[...html.matchAll(/<tr data-s="." data-g="\d+"><td>.*?<code>(.*?)<\/code>/g)].map(x=>x[1]);
assert.deepEqual([...keys].sort(),table.sort());
const rows=[...html.matchAll(/<tr data-s="(.)" data-g="(\d+)"><td>.*?<strong>(.*?)<\/strong><code>(.*?)<\/code>.*?<\/span><\/td><td>(.*?)<a href="(.*?)"/g)];
assert.equal(rows.length,118);
const totals={P:0,D:0,F:0,L:0,N:0};
for(const [,state,group,title,field,note,source] of rows){
  assert.ok(Object.hasOwn(totals,state) && Number(group)>0 && Number(group)<=11 && title && note,field);
  assert.ok(keys.has(field) && fs.existsSync(path.resolve(root,'docs',source)),field);
  totals[state]++;
}
assert.deepEqual(totals,{P:49,D:8,F:24,L:23,N:14});
console.log('PASS rows, states and links',totals);
const links=[...html.matchAll(/<a href="([^"]+)"/g)].map(x=>x[1]);
for(const f of links){if(f.startsWith('#'))assert.ok(html.includes('id="'+f.slice(1)+'"'),f);else assert.ok(fs.existsSync(path.resolve(root+'/docs',f)),f)}
const spec=fs.readFileSync(root+'/server/src/main/java/io/cloudweave/catalog/AgentSpec.java','utf8');
const fields=[...spec.split('public AgentSpec(')[0].matchAll(/(?:String|Mode|RunLimits|StudioSpec|int| String>) (\w+)[,)]/g)].map(x=>x[1]);
assert.equal(fields.length,19);
const section=html.split('<h3 id="fields">')[1].split('</table>')[0];
for (const f of fields)assert.ok(section.includes('<code>'+f+'</code>'),f);
console.log('PASS YAML field set matches',keys.size,'from',articles.length,'topics.',fields.length,'AgentSpec fields.',links.length,'working links.');


for(const [test,prefix] of [['ch09c','Q'],['扩展面试题库','S']]){
const file=fs.readdirSync(ref,{recursive:true}).find(f=>f.includes(test)&&f.endsWith('.md'));
const ids=Array.from(fs.readFileSync(path.join(ref,file),'utf8').matchAll(/^### 题 (\d+)：/gm),m=>prefix+m[1].padStart(2,'0'));
const delivered=Array.from(html.matchAll(/<details class="q" id="([QS]\d+)"/g),m=>m[1]).filter(s=>s.startsWith(prefix));
assert.deepEqual(ids,delivered);console.log('PASS reference IDs',prefix,ids.length);
}
