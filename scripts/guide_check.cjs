// Run with Node.js and Playwright against the checked-in offline manual.
const { chromium } = require('playwright');
const { pathToFileURL } = require('node:url');
const { resolve, dirname } = require('node:path');
const assert = require('node:assert/strict');

async function checkPerformanceReport(page) {
  const results = require('../docs/verification/07-performance.json');
  const rows = await page.locator('#measure .table').first().locator('tbody tr').evaluateAll(
    items => items.map(row => Array.from(row.cells, cell => cell.textContent))
  );
  const scenarios = {healthy:'健康', quarter:'每四次故障一次', outage:'主模型持续故障'};
  const methods = {direct:'直接调用', retry:'同模型重试', backup:'直接主备', breaker:'主备 + 熔断'};
  assert.equal(rows.length, 12);
  for (const [name, {samples, summary}] of Object.entries(results)) {
    const [scenario, method] = name.split('-');
    const row = rows.find(r => r[0] === scenarios[scenario] && r[1] === methods[method]);
    assert.ok(row, name);
    const sorted = samples.map(s => s.ms).sort((a, b) => a - b);
    assert.equal(sorted.length, 24);
    assert.equal(summary.n, sorted.length);
    const sum = key => samples.reduce((total, sample) => total + Number(sample[key]), 0);
    assert.equal(summary.success, sum('ok'));
    assert.equal(summary.calls, sum('calls'));
    assert.equal(summary.skipped, sum('opened'));
    // Samples have two decimal places. Displayed percentiles are rounded to one.
    assert.ok(Math.abs((sorted[11] + sorted[12]) / 2 - summary.p50) <= .05001);
    assert.ok(Math.abs(sorted[22] - summary.p95) <= .05001);
    assert.deepEqual(row.slice(2).map(Number),
      [summary.success, summary.p50, summary.p95, summary.calls, summary.skipped]);
  }
  assert.equal(Object.keys(results).length, 12);
  console.log('PASS 288 observations, 12 summaries and all comparison rows');
}

async function checkCourse(p) {
  const ids = await p.locator('#qList details').evaluateAll(nodes => nodes.map(q => q.id));
  const expected = (letter,n) => Array.from({length:n}, (_,i) => letter+String(i+1).padStart(2,'0'));
  assert.deepEqual(ids, [...expected('Q',52), ...expected('S',25)]);
  assert.equal(await p.locator('.q .drill strong').count(),77);
  assert.equal(await p.locator('.q .qactions a').count(),77);
  for(let i=0;i<6;i++){
    assert.equal(await p.locator('#walkBody article:visible').count(),1);
    assert.ok((await p.textContent('#walkBody article:visible h3')).startsWith((i+1)+' / 6'));
    await p.click('#walkNext');
  }
  assert.equal(await p.locator('#walkPrev').isDisabled(),true);
  await p.click('#walkTabs button:last-child');
  await p.click('#walkPrev');
  assert.match(await p.textContent('#walkBody article:visible pre'),/CW_PENDING/);
  for(const [i,n] of [10,10,8,6,8,10,3,5,4,4,9].entries()){
    await p.selectOption('#qCategory',String(i));
    assert.equal(await p.locator('.q:visible').count(),n);
  }
  await p.click('#qReset');
  await p.fill('#qSearch','Q40');
  assert.equal(await p.locator('.q:visible').count(),1);
  await p.click('#qDraw');
  assert.equal(await p.locator('.q.chosen').getAttribute('id'),'Q40');
  assert.equal(await p.locator('.q[open]').count(),0);
  await p.click('#Q40 summary');
  await p.click('#Q40 .mark');
  await p.fill('#qSearch','');
  await p.check('#qOnly');
  assert.equal(await p.locator('.q:visible').count(),1);
  await p.fill('#qSearch','not-a-cloudweave-question');
  assert.equal(await p.locator('#qDraw').isDisabled(),true);
  await p.click('#topics ~ .table a[href="#S13"]');
  await p.waitForSelector('#S13[open]');
  await p.click('#qClose');
  assert.equal(await p.locator('.q[open]').count(),0);
  await p.click('#qReset');
  console.log('PASS six walkthrough steps, 52 + 25 prompts, 11 groups, follow-ups, draw, review and links');
}

async function checkReadingPath(page) {
  const anchors = selector => page.locator(selector).evaluateAll(nodes => nodes.map(n=>n.hash.slice(1)));
  const ordered = await page.locator('section').evaluateAll(nodes=>nodes.map(n=>n.id));
  assert.deepEqual(await anchors('nav a'),ordered);
  const ids = await page.locator('[id]').evaluateAll(nodes=>nodes.map(n=>n.id));
  assert.equal(new Set(ids).size,ids.length,'duplicate ID breaks offline links');
  assert.equal(await page.locator('.unitCard').count(),8);
  const route = await anchors('#studyPath a');
  assert.equal(route.length,22);
  assert.deepEqual(route,ordered.filter(id=>route.includes(id)));
  assert.deepEqual(route,await anchors('nav a.core'));
  const paths = await page.locator('section .track').evaluateAll(rows=>rows.map(row=>({
    id:row.closest('section').id,
    back:row.firstElementChild.hash.slice(1),
    next:row.lastElementChild.hash.slice(1)
  })));
  assert.deepEqual(paths.map(x=>x.id),ordered);
  route.forEach((id,i)=>{
    const step=paths.find(x=>x.id===id);
    assert.equal(step.back,route[i-1]||'roadmap',id);
    assert.equal(step.next,route[i+1]||'roadmap',id);
  });
  for (const [key,ok] of Object.entries({old:'no',guess:'no',partial:'yes'})){
    await page.click('#firstCase [data-reply="'+key+'"]');
    assert.equal(await page.getAttribute('#firstCase [role=status]','data-pass'),ok);
  }
  const cases={retry:'202',edit:'409',fresh:'第二条运行',resume:'补 6–9',end:'204',late:'先按动作号查证'};
  for(const [key,expected] of Object.entries(cases)){
    await page.click('#packet [data-event="'+key+'"]');
    assert.ok((await page.textContent('#packet [role=status]')).includes(expected));
    assert.equal(await page.locator('#packet [aria-pressed=true]').count(),1);
  }
  await page.fill('#filter','离线推演');
  assert.ok((await anchors('nav a:visible')).includes('run'));
  assert.ok(await page.locator('nav .unit:visible').count()<9);
  await page.fill('#filter','');
  assert.equal(await page.locator('nav .unit:visible').count(),9);
  await page.click('#studyPath a[href="#pitch"]');
  await page.click('#oralExam + p + details summary');
  await page.click('#pitch a[href="#Q36"]');
  await page.waitForSelector('#Q36[open]');
  await page.click('#qClose');
  await page.click('#oralExam + p + details summary');

  const code = name => require('node:fs').readFileSync(resolve(__dirname,
    '../server/src/main/java/io/cloudweave/'+name+'.java'),'utf8');
  assert.ok(code('runtime/GraphRunner').includes('cw.runtime.linear-chat:true'));
  assert.ok(code('runtime/Worker').includes('cw.worker-wake:true'));
  assert.ok(code('runtime/RunApi').includes('cw.events.inline-limit:16'));
  assert.ok(code('catalog/StudioSpec').includes('@Size(max = 6) List<@NotNull @Valid Route> skills'));
  assert.match(await page.textContent('#Q28'), /最多 6 条路由/);
  assert.match(await page.textContent('#graph'), /普通 CHAT 默认启用/);
  assert.equal(await page.locator('#choiceGrid tbody tr').count(),6);
  assert.equal(await page.locator('#releaseWalk tbody tr').count(),4);
  const lesson=await page.locator('#incidentStory + p + .cause').textContent();
  const original=require('../docs/verification/23-saturation.json');
  const followup=require('../docs/verification/24-saturation.json');
  const modes=require('../docs/verification/24-performance.json').computed;
  const minute=original.driver.windows[38];
  for(const n of [minute.success,Math.ceil(minute.success*.99),minute.p99,original.computed.summary.p99,
      modes.old.p99,modes.fast.p99,modes.smart.p99,followup.computed.peakP99,followup.computed.summary.p99]){
    assert.ok(lesson.includes(n.toLocaleString('en-US')),n);
  }
  const [single,mixed]=require('../docs/verification/25-capacity.json').runs.filter(r=>r.offeredPerSec===30);
  const results=await page.textContent('#launch25');
  const rejected=single.rows.filter(r=>r.outcome==='429/RATE_LIMITED').length;
  assert.ok(results.includes(rejected+'/'+single.rows.length));
  for(const mode of ['smart','peer']){
    const offers=mixed.rows.filter(r=>r.mode===mode);
    assert.ok(results.includes(offers.filter(r=>r.outcome==='ok').length+'/'+offers.length));
  }
  const offers=require('../docs/verification/30-capacity.json').runs.flatMap(r=>r.rows);
  const runs=offers.filter(r=>r.mode!=='search');
  const figures=await page.textContent('#dryRun');
  for(const n of [offers.length,runs.length,...[[4,14],[1,5]].map(([short,smart])=>
      runs.reduce((sum,row)=>sum+(row.mode==='short'?short:smart),0))]){
    assert.ok(figures.includes(n.toLocaleString('en-US')),n);
  }
  console.log('PASS learning order, 22 steps, 9 case decisions, interview links, source defaults and evidence');
}

async function inspect(browser) {
  const p=await browser.newPage({viewport:{width:1366,height:900},reducedMotion:'reduce'});
  const problems=[];
  p.on('pageerror',e=>problems.push(e.message));
  p.on('request',req=>{ if(!req.url().startsWith('file:'))problems.push('Network') });
  const manual=resolve(process.argv[2]||resolve(__dirname,'../docs/guide.html'));
  await p.goto(pathToFileURL(manual).href);
  const fs=require('node:fs');
  const links=await p.locator('a[href]').evaluateAll(nodes=>nodes.map(a=>a.getAttribute('href')));
  for(const link of links){
    if(link.startsWith('#'))assert.equal(await p.locator(link).count(),1,link);
    else {
      const [file,anchor] = link.split('#');
      const dest = resolve(dirname(manual),file);
      assert.ok(fs.existsSync(dest),link);
      if(anchor)assert.ok(fs.readFileSync(dest,'utf8').includes('id="'+anchor+'"'),link);
    }
  }
  await checkReadingPath(p);
  const excerpts=await p.locator('#lab pre').allTextContents();
  assert.equal(excerpts.length,2);
  const condensed=s=>s.replace(/\s+/g,'');
  for (const [i,path] of ['runtime/RunStore','model/ChatGateway'].entries()) {
    const source=fs.readFileSync(resolve(__dirname,'../server/src/main/java/io/cloudweave/'+path+'.java'),'utf8');
    assert.ok(condensed(source).includes(condensed(excerpts[i])),path+' teaching excerpt needs review');
  }
  console.log('PASS two Java teaching excerpts match delivery sources');
  const spec=fs.readFileSync(resolve(__dirname,'../server/src/main/java/io/cloudweave/catalog/AgentSpec.java'),'utf8');
  const fields=[...spec.split('public AgentSpec(')[0].matchAll(/(?:String|Mode|RunLimits|StudioSpec|int| String>) (\w+)[,)]/g)].map(x=>x[1]);
  const documented=await p.locator('#fields ~ .table').first().locator('tbody tr td:first-child code').allTextContents();
  assert.deepEqual(documented.sort(),fields.sort());
  console.log('PASS AgentSpec fields',fields.length,'links',links.length);
  assert.equal(await p.locator('section').count(),50);
  assert.equal(await p.locator('#tenancy .aclDrill').count(),6);
  for(const [key,label] of Object.entries({allow:'允许',same:'403',swap:'ACCESS_DENIED',doc:'403',scope:'404',revoke:'401'})){
    await p.locator('#aclCase').selectOption(key, {force:true});
    assert.ok((await p.textContent('#aclOutcome')).startsWith(label));
  }
  assert.equal(await p.locator('figure').count(),55);
  assert.equal(await p.locator('#capabilities .aclDrill').count(),6);
  for(const [scenario,last] of Object.entries({ok:'CW_PENDING',inline:'CW_PENDING',deny:'拒绝',drift:'CONFLICT',retire:'ACCESS_DENIED',drop:'MCP_UNAVAILABLE'})){
    await p.selectOption('#mcpCase',scenario);
    const n=Number((await p.textContent('#mcpCounter')).split('/')[1]);
    assert.ok(n>0 && n<=4);
    for(let i=1;i<n;i++)await p.click('#mcpForward');
    assert.ok(await p.isDisabled('#mcpForward'));
    assert.ok((await p.textContent('#mcpVerdict')).includes(last));
    if(n>1)await p.click('#mcpBack');
  }
  const samples=JSON.parse(fs.readFileSync(resolve(manual,'../verification/09-samples.json'),'utf8'));
  const metrics=await p.locator('#capabilities table').last().locator('tbody tr').evaluateAll(rows=>rows.map(r=>
    [...r.cells].slice(1).map(c=>parseFloat(c.textContent.replaceAll(',','')))));
  for(const [i,name] of ['static','dynamic','deferred'].entries()){
    const raw=samples[name];
    const times=raw.ms.slice().sort((a,b)=>a-b);
    assert.equal(times.length,8);
    assert.equal(metrics[i][0],raw.firstSchemaBytes);
    assert.ok(Math.abs(metrics[i][2]-(times[3]+times[4])/2)<.051);
    assert.ok(Math.abs(metrics[i][3]-times[7])<.051);
  }
  console.log('PASS skill walkthrough, 6 decisions, 6 interview drills, 24 raw MCP comparison timings');
  const bench=JSON.parse(fs.readFileSync(resolve(manual,'../verification/10-samples.json'),'utf8'));
  assert.equal(await p.locator('#retrievalLab .aclDrill').count(),6);
  assert.equal(await p.locator('#ragQuestion option').count(),20);
  const modes=Object.keys(bench.settings);
  for(const [i,q] of (await p.locator('#ragQuestion option').allTextContents()).entries()){
    await p.selectOption('#ragQuestion',String(i));
    const expected=modes.map(mode=>bench.samples.find(row=>row.mode===mode && row.question===q));
    assert.equal(await p.textContent('#ragGold'),expected[0].gold.join(' + ')||'应拒答');
    assert.deepEqual(await p.locator('#ragRows td:nth-child(2)').allTextContents(),
      expected.map(row=>row.rank.join(' → ')||'空'));
  }
  const summary=await p.locator('#ragSummary tbody tr').evaluateAll(rows=>rows.map(r=>
    Array.from(r.cells,x=>x.textContent)));
  for(const [i,m] of modes.entries()){
    const rows=bench.samples.filter(s=>s.mode===m);
    const ms=rows.map(r=>r.ms).sort((a,b)=>a-b);
    const pos=rows.filter(r=>r.gold.length);
    const hits=pos.filter(r=>r.gold.includes(r.rank[0])).length;
    const recall=pos.reduce((s,r)=>s+r.rank.filter(k=>r.gold.includes(k)).length/r.gold.length,0)/pos.length;
    assert.equal(summary[i][1],hits+'/16');
    assert.equal(summary[i][2],(recall*100).toFixed(2)+'%');
    assert.equal(summary[i][3],rows.filter(r=>!r.gold.length&&!r.rank.length).length+'/4');
    assert.ok(Math.abs(+summary[i][4]-(ms[9]+ms[10])/2)<.006);
    assert.equal(+summary[i][5],ms[18]);
    assert.equal(bench.generation.filter(g=>g.mode===m).length,4);
  }
  console.log('PASS 20 labeled questions, 80 ranks, recall, negative empty, p50 and p95 from raw requests');
  const lab=JSON.parse(fs.readFileSync(resolve(manual,'../verification/11-samples.json'),'utf8'));
  assert.equal(await p.locator('#memoryLab .aclDrill').count(),6);
  assert.equal(await p.locator('#memTurn option').count(),14);
  const paths=['WINDOW','STRUCTURED','SHADOW'];
  for(let i=0;i<14;i++){
    await p.selectOption('#memTurn',String(i));
    const cols=await p.locator('#memoryRun tr').evaluateAll(rows=>rows.map(r=>Array.from(r.cells,c=>c.textContent).slice(1)));
    const expected=paths.map(mode=>lab.rows.find(r=>r.mode===mode&&r.trial===1&&r.turn===i+1));
    assert.deepEqual(cols,expected.map(r=>[r.recent,r.fields,r.historyTokens,r.seen.join(' + ')||'无',r.elapsedMs].map(String)));
  }
  const memoryTable=await p.locator('#memMetrics tbody tr').evaluateAll(rows=>rows.map(r=>Array.from(r.cells,c=>c.textContent).slice(1)));
  for(const [i,m] of paths.entries()){
    const rows=lab.rows.filter(r=>r.mode===m&&r.turn>1);
    const latency=rows.map(r=>r.elapsedMs).sort((a,b)=>a-b);
    const tests=rows.filter(r=>r.expected.length);
    const correct=tests.filter(r=>r.expected.join()===r.seen.join()).length;
    const hits=tests.reduce((sum,r)=>sum+r.expected.filter(v=>r.seen.includes(v)).length,0);
    const wrong=tests.filter(r=>r.seen.some(v=>!r.expected.includes(v))).length;
    const matches=rows.filter(r=>r.shadow==='MATCH').length;
    assert.equal(rows.length,26);
    assert.equal(tests.length,8);
    assert.deepEqual(memoryTable[i],[correct+'/8',hits+'/16',wrong+'/8',rows.reduce((s,r)=>s+r.historyTokens,0),
      (latency[12]+latency[13])/2,latency[24],matches?matches+'/26':'—'].map(String));
  }
  console.log('PASS memory replay, 84 original turns, budget, fact coverage and latency by mode');
  await p.click('nav [href="#opsLab"]');
  assert.equal(await p.locator('#opsLab .aclDrill').count(),8);
  const route=()=>p.locator('#opsOutcome').innerText();
  assert.match(await route(),/切到备用模型/);
  await p.uncheck('#opsAllow');
  assert.match(await route(),/本次拒绝/);
  await p.check('#opsAllow');
  await p.fill('#opsTokens','1000');
  await p.fill('#opsCash','4.4');
  assert.match(await route(),/主模型获准/);
  await p.fill('#opsTokens','599');
  assert.match(await route(),/本次拒绝/);
  await p.click('#opsReset');
  for(const tag of ['before','samples','live']){
    const dataset=require('../docs/verification/12-'+tag+'.json');
    for(const [name,{summary:s,rows,rates}] of Object.entries(dataset)){
      const nearest=(k,pct)=>rows.map(r=>r[k]).sort((a,b)=>a-b)[Math.ceil(rows.length*pct)-1];
      for(const k of ['ms','total','queue','lockUs'])assert.deepEqual(s[k],[.5,.95,.99].map(pct=>nearest(k,pct)));
      const calls=rows.flatMap(r=>r.calls).filter(c=>c.basis!=='NONE');
      assert.equal(s.ok,rows.filter(r=>r.ok&&r.answerOk).length);
      assert.equal(s.calls,calls.length);
      assert.equal(s.estimated,calls.filter(c=>c.basis==='ESTIMATED').length);
      assert.equal(s.tokens,calls.reduce((n,c)=>n+c.input_tokens+c.output_tokens,0));
      assert.equal(s.downgraded,calls.filter(c=>c.decision==='DOWNGRADE').length);
      const rate=tag==='live'?rates[name==='routeA'?'chat/deepseek-v4-flash':'alt/qwen3.6-flash']:rates['lab/ok'];
      assert.equal(s.nano,calls.reduce((n,c)=>n+c.input_tokens*rate.input+c.output_tokens*rate.output,0));
      if(tag==='samples'){
        const cells=await p.locator('#opsScores [data-plan="'+name+'"] td').allInnerTexts();
        assert.deepEqual(cells.slice(1),[s.ok+'/'+rows.length,s.calls,s.estimated,s.ms.join(' / '),s.queue[1],s.lockUs[1]/1000].map(String));
      }
    }
  }
  console.log('PASS budget choices, raw charges, percentiles and 329 requests across 3 trials');
  const fits=async()=>assert.ok(await p.evaluate(()=>document.documentElement.scrollWidth<=window.innerWidth));
  await fits();
  await p.click('nav [href="#workflowLab"]');
  assert.equal(await p.locator('#workflowLab .aclDrill').count(),8);
  for(const [mode,pattern] of Object.entries({ok:'复用之前',route:'普通问答',fail:'线路查询失败',deny:'无对应工单权限',dup:'409'})){
    await p.selectOption('#wfScene',mode);
    const captions=[];
    for(let i=0;i<7;i++){
      captions.push(await p.textContent('#wfText'));
      if(await p.isDisabled('#wfNext')) break;
      await p.click('#wfNext');
    }
    assert.ok(captions.some(c=>c.includes(pattern)),mode);
    assert.ok((await p.textContent('#wfMeter')).includes(mode==='route'?'1 次':'2 次'));
    await p.click('#wfPrev');
    assert.ok(await p.isEnabled('#wfNext'));
  }
  const flowSamples=require('../docs/verification/13-samples.json').samples;
  for(const [mode,rows] of Object.entries(flowSamples)) {
    const ms=rows.map(r=>r.ms).sort((a,b)=>a-b);
    assert.equal(ms.length,10);
    assert.ok(rows.every(r=>r.correct && r.calls===rows[0].calls));
    const cells=await p.locator('#wfBench [data-mode="'+mode+'"] td').allInnerTexts();
    assert.deepEqual(cells.slice(1,4).map(Number),[rows[0].calls,ms[4],ms[9]]);
  }
  console.log('PASS workflow walkthrough, 5 scenarios, 8 drills, 50 raw timings');
  await p.click('nav [href="#productionLab"]');
  assert.equal(await p.locator('#productionLab .aclDrill').count(),8);
  for(const [key,prefix] of Object.entries({job:'409',owner:'403',box:'停止',raw:'314',restore:'复用'})){
    await p.selectOption('#prodCase',key);
    assert.ok(await p.isHidden('#prodVerdict'));
    await p.click('#prodAnswer');
    assert.ok((await p.textContent('#prodVerdict')).startsWith(prefix));
  }
  for(const [ok,failed,prefix] of [[9,1,'回退'],[8,1,'继续'],[10,1,'保留'],[10,0,'保留']]){
    await p.fill('#prodOk',String(ok));
    await p.fill('#prodBad',String(failed));
    assert.ok((await p.textContent('#prodRoute')).startsWith(prefix));
  }
  const benchmark=require('../docs/verification/14-samples.json');
  for(const [key,rows] of Object.entries(benchmark.samples)){
    const cells=await p.locator('#prodBench [data-case="'+key+'"] td').allInnerTexts();
    const times=rows.map(r=>r.ms).sort((a,b)=>a-b);
    assert.equal(times.length,10);
    assert.ok(rows.every(r=>r.ok&&r.calls===2&&r.chars===Number(cells[1])));
    assert.deepEqual(cells.slice(2,4).map(Number),[times[4],times[9]]);
  }
  console.log('PASS 5 production decisions, 8 drills, release thresholds, 30 tool samples');
  await p.click('nav [href="#launchLab"]');
  assert.equal(await p.locator('#launchLab .aclDrill').count(),8);
  for(const [key,prefix] of Object.entries({peer:'个人试点',team:'团队助手',retry:'原运行',revoke:'404',deny:'404',mcp:'停止重放'})){
    await p.selectOption('#adCase',key);
    assert.ok(await p.isHidden('#adVerdict'));
    await p.click('#adExplain');
    assert.ok((await p.textContent('#adVerdict')).startsWith(prefix));
  }
  for(const [n,expected] of [[9,'拒绝'],[8,'通过'],[0,'请输入'],[1,'通过']]){
    await p.fill('#adTokens',String(n));
    assert.ok((await p.textContent('#adBudget')).startsWith(expected));
  }
  await p.click('nav [href="#businessLab"]');
  for(const [name,prefix] of Object.entries({timeout:'VERIFY',replay:'409',lost:'MANUAL',drift:'409',reset:'VERIFY'})){
    await p.selectOption('#case16',name);
    await p.click('#answer16');
    assert.ok((await p.textContent('#result16')).startsWith(prefix));
  }
  const current=require('../docs/verification/16-samples.json');
  for(const [name,tests] of Object.entries(current.runs)){
    const cells=await p.locator('#perf16 [data-lab="'+name+'"] td').allInnerTexts();
    for(const [index,clients] of ['1','4','8','16'].entries()){
      const samples=tests.flatMap(t=>t[clients].samples);
      assert.equal(samples.length,128);
      assert.ok(samples.every(row=>row[3]==='ok'));
      const rates=(128/tests.reduce((total,t)=>total+t[clients].seconds,0)).toFixed(2);
      const p95=samples.map(row=>row[2]).sort((a,b)=>a-b)[121];
      assert.equal(cells[index+1],rates+' / '+p95);
    }
  }
  assert.equal(await p.locator('#businessLab .aclDrill').count(),8);
  console.log('PASS business decisions, 2048 measured operations and published P95/throughput');
  {
    await p.click('nav [href="#scaleLab"]');
    for(const [name,prefix] of Object.entries({notice:'轮询',swap:'409',doc:'停止展示',crash:'GET',accept:'MANUAL'})){
      await p.selectOption('#case17',name);
      await p.click('#reveal17');
      assert.ok((await p.textContent('#result17')).startsWith(prefix));
    }
    assert.equal(await p.locator('#scaleLab .aclDrill').count(),8);
    const report=require('../docs/verification/17-retrieval.json');
    const modes=['KEYWORD','VECTOR','HYBRID','RERANK'];
    const ranks=await p.locator('#rank17 tbody tr').evaluateAll(rows=>rows.map(r=>Array.from(r.cells).slice(1).map(c=>Number(c.textContent))));
    for(const version of [report.base,report.intermediate,report.final]){
      assert.equal(version.length,600);
      assert.deepEqual(version.map(({micros,...rest})=>rest),report.final.map(({micros,...rest})=>rest));
    }
    for(const [i,mode] of modes.entries()){
      const rows=report.final.filter(r=>r.mode===mode);
      const yes=rows.filter(r=>r.kind!=='denied');
      assert.equal(yes.length,120);
      assert.ok(rows.every(r=>r.kind!=='denied'||r.returned===0));
      const p95=rows.map(r=>r.micros).sort((a,b)=>a-b)[142]/1000;
      const mrr=Number((yes.reduce((s,r)=>s+(r.rank?1/r.rank:0),0)/120).toFixed(4));
      assert.deepEqual(ranks[i],[yes.filter(r=>r.rank===1).length,yes.filter(r=>r.rank>0).length,mrr,p95]);
    }
    const load17=require('../docs/verification/17-performance.json').runs;
    for(const [i,match] of [x=>x.clients===16&&!x.reuse,x=>x.clients===8&&x.reuse,x=>x.clients===16&&x.bounded].entries()){
      const row=await p.locator('#load17 tbody tr').nth(i).locator('td').allTextContents();
      const values=[load17.bounded17,load17.tuned17].map(run=>{
        const levels=run.levels.filter(match);
        const rows=levels.flatMap(level=>level.samples);
        assert.equal(rows.length,+row[1]);
        assert.ok(rows.every(r=>r[1]==='ok'));
        return [(rows.length/levels.reduce((n,l)=>n+l.seconds,0)).toFixed(2),
          rows.map(r=>r[2]).sort((a,b)=>a-b)[Math.ceil(.95*rows.length)-1].toFixed(2)];
      });
      for(const j of [0,1])assert.equal(row[j+2],values.map(x=>x[j]).join(' → '));
    }
    const sustained=require('../docs/verification/17-endurance.json');
    assert.equal(sustained.samples.length,7200);
    assert.equal(sustained.samples.filter(x=>x[5]).length,720);
    assert.ok(sustained.samples.every(x=>x[3]==='ok'));
    assert.equal(sustained.samples.map(x=>x[2]).sort((a,b)=>a-b)[6839],122);
    console.log('PASS staged retrieval, personal memory drills, interleaved performance and 900s endurance');
  }
  const soak=require('../docs/verification/15-soak.json');
  assert.equal(soak.seconds,900);
  assert.ok(soak.samples.every(row=>row[3]==='ok'));
  const percentiles=rows=>{
    const sorted=rows.map(row=>row[2]).sort((a,b)=>a-b);
    return [50,95,99].map(p=>sorted[Math.ceil(sorted.length*p/100)-1]);
  };
  for(const name of Object.keys(soak.cases)){
    const rows=soak.samples.filter(row=>row[1]===name);
    const cells=await p.locator('#adBench [data-case="'+name+'"] td').allInnerTexts();
    assert.deepEqual(cells.slice(1).map(Number),[rows.length,...percentiles(rows)]);
  }
  const bars=await p.locator('#launchLab [data-p95]').allTextContents();
  assert.equal(bars.length,5);
  bars.forEach((txt,i)=>assert.equal(parseInt(txt),percentiles(soak.samples.filter(x=>Math.floor(x[0]/180)===i))[1]));
  const ramp=require('../docs/verification/15-ramp.json');
  for(const [clients,report] of Object.entries(ramp)){
    const cells=await p.locator('#adRamp [data-level="'+clients+'"] td').allInnerTexts();
    assert.equal(report.samples.length,64);
    assert.ok(report.samples.every(r=>r[3]==='ok'));
    assert.deepEqual(cells.map(Number),[Number(clients),64,report.successfulPerSecond,...percentiles(report.samples)]);
  }
  console.log('PASS 4 load levels and 256 raw samples');
  console.log('PASS 6 admission scenarios, 8 interviews, atomic budget, soak samples and 5 windows',soak.samples.length);
  await checkCourse(p);
  {
    await p.click('nav [href="#pilotLab"]');
    assert.equal(await p.locator('#pilotLab .aclDrill').count(),8);
    await p.fill('#lost18','200');
    assert.match(await p.textContent('#cost18'),/31\.25/);
    await p.fill('#lost18','1000');
    assert.match(await p.textContent('#cost18'),/无法计算/);
    for(const [k,prefix] of Object.entries({quota:'503',blind:'不通过',review:'409',order:'502',short:'分开报告'})){
      await p.selectOption('#case18',k);
      await p.click('#reveal18');
      assert.ok((await p.textContent('#answer18')).startsWith(prefix));
    }
    const blind=require('../docs/verification/18-blind.json');
    const scores={...blind.replay.total,...blind.local.total};
    const displayed=await p.locator('#blind18 tbody tr').evaluateAll(rows=>rows.map(r=>[...r.cells].map(c=>c.textContent)));
    assert.equal(displayed.length,7);
    for(const [method,...row] of displayed){
      const expected=scores[method];
      assert.deepEqual(row.map(Number),[expected.hit1,expected.recall,expected.mrr,expected.ndcg,expected.falseReturns]);
      assert.equal(expected.decision,'FAIL');
    }
    const cpu=require('../docs/verification/18-performance.json').summary;
    const cpuRows=await p.locator('#cpu18 tbody tr').evaluateAll(rows=>rows.map(r=>[...r.cells].slice(1).map(c=>Number(c.textContent))));
    assert.deepEqual(cpuRows,[cpu.control.reuse,cpu.direct.reuse].map(m=>[m.appMs,m.combinedMs,m.connection.rps,m.bounded.rps,m.p95ms]));
    const saturation=require('../docs/verification/18-saturation.json');
    assert.equal(saturation.windows.length,30);
    assert.equal(saturation.restored,true);
    assert.equal(saturation.windows.reduce((a,w)=>a+w.success,0),saturation.summary.success);
    assert.equal(saturation.summary.success,saturation.proof.runs);
    assert.equal(saturation.proof.wrongTerminal,0);
    assert.equal(+await p.textContent('#success18'),saturation.summary.success);
    console.log('PASS local blind scores, 30 one-minute windows, pilot drills and cost calculator');
  }
  await p.fill('#filter','OpenViking');
  {
    await p.fill('#filter','');
    await p.click('nav [href="#evidenceLab"]');
    assert.equal(await p.locator('#evidenceLab .aclDrill').count(),8);
    await p.fill('#rpm19','12000');
    assert.match(await p.textContent('#budget19'),/90 次\/秒/);
    await p.fill('#qps19','0');
    assert.match(await p.textContent('#budget19'),/正整数/);
    await p.fill('#qps19','100');
    await p.fill('#rpm19','3000');
    assert.match(await p.textContent('#budget19'),/45 次\/秒/);
    for(const [q,mode,expected] of [[0,'OFF','误取'],[0,'TOPIC','正确拒答'],
      [1,'TOPIC','正确拒答'],[2,'TOPIC','找全证据'],[3,'TOPIC','误取'],
      [3,'FIELDS','正确拒答'],[4,'FIELDS','误取'],[5,'STRICT','漏召回']]){
      await p.selectOption('#question19',String(q));
      await p.selectOption('#policy19',mode);
      await p.click('#reveal19');
      assert.ok((await p.textContent('#result19')).startsWith(expected));
    }
    const perf=require('../docs/verification/19-performance.json').summary;
    const cells=async id=>p.locator('#'+id+' tbody tr').evaluateAll(rows=>
      rows.map(r=>[...r.cells].slice(1).map(c=>c.textContent)));
    const cpu=await cells('cpu19');
    for(const [i,label] of ['baseline','trial','poll25','release','c1','hot'].entries()){
      const a=perf[label]['bridge/short12'], b=perf[label]['bridge/keep8'];
      assert.deepEqual(cpu[i],[a.appMs,a.rps,b.rps,b.cvPct+'%',b.p95ms].map(String));
    }
    const rag=require('../docs/verification/19-evidence.json').metrics;
    const results=await cells('rag19');
    for(const [i,key] of ['history/VECTOR','history/RERANK','history/HYBRID','history/KEYWORD',
                            'new/BM25','transfer/BM25'].entries()){
      assert.deepEqual(results[i],['OFF','ID','COVER','TOPIC','FIELDS','STRICT'].map(profile=>{
        const m=rag[key].total[profile];
        return Number((m.recall*100).toFixed(2))+'% · '+m.falseReturns+'/'+m.negatives;
      }));
    }
    const longRun=require('../docs/verification/19-saturation.json');
    assert.equal(longRun.windows.length,40);
    assert.equal(longRun.restored,true);
    assert.equal(+await p.textContent('#done19'),longRun.proof.runs);
    assert.deepEqual((await cells('soak19')).map(row=>row.map(Number)),
      longRun.computed.periods.map(r=>[r.success,r.rps,r.p95,r.appMs,r.dbMs,r.dbMiB]));
    assert.deepEqual(await cells('pace19'),['keep8','pace80','pace45'].map(name=>{
      const r=perf.hot['paced/'+name];
      return [r.ok+' / '+r.attempts,String(r.rps),r.cvPct+'%',String(r.p95ms)];
    }));
    await p.fill('#filter','openviking');
    console.log('PASS 6 JVM/transport arms, admission budget, 36 evidence metrics, 8 replay decisions');
  }
  {
    await p.fill('#filter','');
    await p.click('nav [href="#windowLab"]');
    assert.equal(await p.locator('#windowLab .aclDrill').count(),8);
    for(const [cut,count] of [[0,45],[99,45],[100,44],[499,44],[500,43],[849,43],[850,42],[999,42]]){
      await p.locator('#boundary20').evaluate((node,n)=>{
        node.value=n;
        node.dispatchEvent(new Event('input',{bubbles:true}));
      },cut);
      assert.ok((await p.textContent('#edge20')).endsWith('= '+count+' 次'));
    }
    for(const [q,mode,expected] of [[0,'FIELDS','误取'],[0,'BOUND','正确拒答'],[1,'FACTS','找全证据'],
       [2,'BOUND','正确拒答'],[3,'BOUND','正确拒答'],[4,'FACTS','漏召回'],[5,'FACTS','误取'],
       [6,'FACTS','正确拒答'],[7,'STRICT','漏召回']]){
      await p.selectOption('#question20',String(q));
      await p.selectOption('#policy20',mode);
      await p.click('#judge20');
      assert.ok((await p.textContent('#outcome20')).startsWith(expected),q+' '+mode);
    }
    const cells=async id=>p.locator('#'+id+' tbody tr').evaluateAll(rows=>
      rows.map(row=>[...row.cells].slice(1).map(c=>c.textContent)));
    const comparisons=require('../docs/verification/20-performance.json');
    const cost=await cells('traffic20');
    for (const [i,label] of ['before','ref','direct','verify','control','second'].entries()){
      const d=comparisons[label].computed;
      const a=d.afterFirst;
      assert.deepEqual(cost[i].map(Number),[d.overall.rps,a.rps,a.p95,a.appMs,a.dbMs,d.admissionTailMs]);
    }
    const micro=require('../docs/verification/20-windows.json');
    assert.deepEqual(await p.locator('#micro20 tbody tr td:first-child').allTextContents(),
      [...Array(4).fill('0'),...Array(4).fill('60,000')]);
    assert.deepEqual(await cells('micro20'),[micro.summary,micro.archive.summary].flatMap(sql=>
      [60,600,6000,18000].map(n=>[String(n),
        ...['DIRECT','VERIFY','SECOND'].map(k=>sql[n][k].p50us+' / '+sql[n][k].p95us)])));
    const rag=require('../docs/verification/20-entities.json');
    assert.deepEqual(await cells('quality20'),['OFF','FIELDS','BOUND','FACTS','STRICT'].map(k=>{
      const a=rag.metrics['transfer/BM25'].total[k], b=rag.metrics['challenge/BM25'].total[k];
      return [a.falseReturns+'/'+a.negatives,Number((b.recall*100).toFixed(2))+'%',
        b.falseReturns+'/'+b.negatives,String(rag.timing[k].p95UsPerQuery)];
    }));
    const run=require('../docs/verification/20-saturation.json');
    assert.equal(run.windows.length,50);
    assert.equal(+await p.textContent('#done20'),run.proof.runs);
    assert.deepEqual((await cells('soak20')).map(r=>r.map(Number)),
      run.computed.periods.map(w=>[w.success,w.rps,w.p95,w.p99,w.appMs,w.dbMs,w.dbMiB]));
    await p.fill('#filter','openviking');
    console.log('PASS 8 cutoff edges, 9 entity decisions, 6 HTTP arms, 4 SQL volumes and 50 minutes');
  }
  const matches=await p.locator('section').evaluateAll(items=>items
    .filter(section=>section.textContent.toLowerCase().includes('openviking')).map(s=>'#'+s.id));
  assert.ok(matches.length>0 && matches.length<40 && matches.includes('#memory'));
  assert.deepEqual(await p.locator('nav a:visible').evaluateAll(links=>links.map(a=>a.hash)),matches);
  await p.locator('nav [href="#memory"]').click();
  await p.fill('#filter','');
  await p.click('[href="#graph"]');
  await p.click('.modes button:text-is("AGENT")');
  assert.match(await p.textContent('#detail'),/重新决策/);
  await p.click('.modes button:text-is("COMPOSED")');
  assert.match(await p.textContent('#detail'),/可选工具/);
  await p.click('nav [href="#measure"]');
  await checkPerformanceReport(p);
  for(const [k,t] of [['healthy','24 轮 / 24 次'],['quarter','24 轮 / 30 次'],['outage','24 轮 / 26 次']]){
   await p.selectOption('#workload',k);
   assert.equal(await p.locator('[data-chart]:visible').count(),1);
   assert.equal(await p.locator('[data-chart]:visible .meterRow span').last().textContent(),t);
  }
  await p.click('nav [href="#tests"]');
  await p.locator('#tests summary').last().click();
  assert.equal(await p.locator('details[open]').count(),1);
  {
    await p.click('nav [href="#studioLab"]');
    assert.equal(await p.locator('#studioLab .aclDrill').count(),8);
    const sample=require('../docs/verification/21-performance.json');
    const rows=await p.locator('#bench21 tbody tr').evaluateAll(items=>items.map(r=>[...r.cells].slice(1).map(c=>Number(c.textContent))));
    assert.equal(rows.length,5);
    for(const [i,arm] of ['http_get','http_json','mcp','routed','deferred'].entries()){
      const trials=sample.samples[arm];
      const sorted=trials.map(x=>x.ms).sort((a,b)=>a-b);
      assert.ok(trials.every(t=>t.events===(i===4?14:8)&&t.calls.length===(i===4?3:1)));
      assert.deepEqual(rows[i],[trials.length,trials[0].calls.length,trials[0].events,sorted[14],sorted[28]]);
    }
    for(const [index,term] of ['通过','对象授权','参数锁定','封闭对象','契约漂移','工具结果','输出契约'].entries()){
      await p.selectOption('#case21',{index});await p.click('#reason21');
      assert.ok((await p.textContent('#result21')).includes(term));
    }
    await p.locator('#count21').evaluate(el=>{el.value=3;el.dispatchEvent(new Event('input'));});
    assert.match(await p.textContent('#budget21'),/超出/);
    await p.uncheck('#search21');
    assert.match(await p.textContent('#budget21'),/剩余 0/);
    console.log('PASS 7 contract decisions, skill costs, 8 interview drills, 150 measured requests');
  }
  {
    await p.click('nav [href="#intelligenceLab"]');
    assert.equal(await p.locator('#intelligenceLab .aclDrill').count(),10);
    assert.match(await p.textContent('#pick22'),/抢修/);
    await p.fill('#threshold22','95');
    assert.match(await p.textContent('#pick22'),/只保留/);
    await p.selectOption('#phrase22',{index:1});
    assert.match(await p.textContent('#pick22'),/抢修/);
    await p.selectOption('#mode22','VECTOR');
    assert.match(await p.textContent('#pick22'),/只保留/);
    await p.fill('#threshold22','72');
    await p.selectOption('#phrase22',{index:2});
    assert.match(await p.textContent('#pick22'),/计费/);
    await p.selectOption('#mode22','KEYWORD');
    assert.match(await p.textContent('#pick22'),/只保留/);
    const terms=['允许','参数锁定','联合授权','空集合','回退','费用','版本冲突','并发拒绝','独立任务'];
    for(const [index,term] of terms.entries()){
      await p.selectOption('#case22',{index});await p.click('#explain22');
      assert.ok((await p.textContent('#verdict22')).includes(term),term);
    }
    const perf=require('../docs/verification/22-performance.json');
    const load=require('../docs/verification/22-saturation.json');
    const cells22=id=>p.locator('#'+id+' tbody tr').evaluateAll(items=>items.map(row=>[...row.cells].map(c=>c.textContent)));
    const {routes,pools}=perf.computed;
    const other=perf.concurrent.computed;
    const names={KEYWORD:'关键词',HYBRID:'混合',VECTOR:'向量'};
    assert.deepEqual(await cells22('routes22'),routes.map((r,i)=>[r.side==='tool'?'工具':'技能',names[r.mode],
      r.correct+'/'+r.success,r.missed,r.wrong,r.p50,r.p95,other.routes[i].p95].map(String)));
    assert.deepEqual(await cells22('pools22'),pools.map((r,i)=>[r.size,r.success,r.warmup,r.p50,r.p95,other.pools[i].p95].map(String)));
    assert.deepEqual(await cells22('long22'),load.computed.periods.map(r=>[r.begin+'–'+r.end,r.success,r.rps,r.p50,r.p95,r.p99,r.appCpuMs,r.rssMiB.toFixed(1)].map(String)));
    assert.equal(load.driver.windows.length,60);
    assert.equal(load.computed.summary.success,load.database.runs.total);
    assert.equal(load.database.runs.bad_route,0);
    console.log('PASS semantic threshold, literal precedence, 9 decisions, 10 drills, two comparison sets and 60 minutes');
  }
  await p.click('nav [href="#experienceLab"]');
  assert.equal(await p.locator('#experienceLab .aclDrill').count(),10);
  assert.match(await p.textContent('#candidate23'),/证据不足/);
  await p.fill('#count23','3');
  assert.match(await p.textContent('#candidate23'),/等待评测与复核/);
  await p.check('#review23');
  assert.match(await p.textContent('#candidate23'),/允许申请发布/);
  await p.check('#change23');
  assert.match(await p.textContent('#candidate23'),/拒绝沿用/);
  await p.click('nav [href="#qualityLab"]');
  const actual24=require('../docs/verification/24-saturation.json').driver.windows;
  assert.equal(await p.locator('#minutes24 rect').count(),121);
  assert.match(await p.textContent('#trace24'),/4776 → /);
  for(const minute of [1,39,60]){
    await p.fill('#minute24',String(minute));
    assert.ok((await p.textContent('#trace24')).includes('→ '+actual24[minute-1].p99+' ms'));
  }
  await p.click('#worstMinute24');
  assert.ok((await p.textContent('#trace24')).includes('→ '+Math.max(...actual24.map(w=>w.p99))+' ms'));
  await p.selectOption('#round24','incident');
  await p.click('#worstMinute24');
  assert.equal(await p.inputValue('#minute24'),'53');
  assert.match(await p.textContent('#trace24'),/5227 ms/);
  await p.fill('#minute24','17');
  assert.match(await p.textContent('#trace24'),/失败 1 次/);
  await p.selectOption('#round24','retest');
  assert.match(await p.textContent('#decision24'),/误触发/);
  await p.selectOption('#error24','falseNegative');
  assert.match(await p.textContent('#decision24'),/仍缺 1 票/);
  await p.selectOption('#votes24','2');
  assert.match(await p.textContent('#decision24'),/可以申请发布/);
  await p.selectOption('#line24','100');
  assert.match(await p.textContent('#decision24'),/未达到/);
  await p.check('#issue24');
  assert.match(await p.textContent('#decision24'),/暂停晋级/);
  await p.click('nav [href="#launch25"]');
  assert.match(await p.textContent('#estimate25'),/6 个执行位.*1960.00/);
  await p.fill('#seconds25','15');
  assert.match(await p.textContent('#estimate25'),/18 个执行位.*超过/);
  await p.fill('#seconds25','5');
  await p.selectOption('#tier25','2000');
  assert.match(await p.textContent('#estimate25'),/24 个执行位.*7840.00/);
  await p.click('nav [href="#launch26"]');
  assert.match(await p.textContent('#read26'),/8.307 ms.*1.015 ms/);
  await p.click('nav [href="#launch27"]');
  assert.match(await p.textContent('#gateway27'),/管理入口返回 404/);
  await p.click('nav [href="#launch28"]');
  await p.selectOption('#case28','1');
  assert.match(await p.textContent('#result28'),/新增 0 次/);
  await p.selectOption('#case28','3');
  assert.match(await p.textContent('#result28'),/SUSPENDED/);
  await p.click('nav [href="#launch29"]');
  await p.click('#retry29');
  assert.match(await p.textContent('#out29'),/重复副作用/);
  await p.click('#hold29');
  assert.match(await p.textContent('#out29'),/3 笔/);
  await p.click('nav [href="#launch30"]');
  assert.match(await p.textContent('#verdict30'),/暂缓放量/);
  const choices30=p.locator('#gate30 input');
  await choices30.nth(0).uncheck();
  assert.match(await p.textContent('#verdict30'),/停止放量/);
  await choices30.nth(0).check();
  await choices30.nth(2).check();
  await choices30.nth(3).check();
  assert.match(await p.textContent('#verdict30'),/人工上线评审/);
  const figures=await p.evaluate(()=>[...document.querySelectorAll('figure svg')].map(svg=>[...svg.querySelectorAll('g')].every(g=>{
  const rect=g.querySelector('rect').getBoundingClientRect();
  return [...g.querySelectorAll('text')].every(t=>t.getBoundingClientRect().left>=rect.left-1 && t.getBoundingClientRect().right<=rect.right+1);
  })));
  console.log('diagram labels fit',figures);
  assert.ok(figures.every(Boolean));
  await p.click('nav [href="#matrix"]');
  assert.equal(await p.locator('#cwCompare tbody tr:visible').count(),118);
  await p.selectOption('#cwGroup','10');
  assert.equal(await p.locator('#cwCompare tbody tr:visible').count(),12);
  await p.fill('#cwQuery','failover');
  assert.equal(await p.locator('#cwCompare tbody tr:visible').count(),2);
  const downloadPromise=p.waitForEvent('download');
  await p.click('#cwSave');
  const down=await downloadPromise;
  const csv=require('node:fs').readFileSync(await down.path(),'utf8');
  assert.equal(csv.split('\n').length,3);
  assert.ok(csv.includes('faultTolerance.failover.chain'));
  await p.fill('#cwQuery','nowhere56789');
  assert.equal(await p.locator('#cwCompare tbody tr:visible').count(),0);
  assert.equal(await p.locator('#cwEmpty').isVisible(),true);
  await p.click('#cwClear');
  for(const [s,n] of Object.entries({P:58,D:8,F:25,L:20,N:7})){
   await p.click('[data-pick="'+s+'"]');
   assert.equal(await p.locator('#cwCompare tbody tr:visible').count(),n);
  }
  await p.click('#cwClear');
  await p.setViewportSize({width:390,height:844});
  await p.click('#packet [data-event=resume]');
  await fits();
  await p.fill('#qSearch','S25');
  await p.click('#S25 summary');
  await fits();
  await p.click('#qReset');
  await p.click('#qClose');
  await p.click('#mobile button');
  await p.click('nav [href="#overview"]');
  await p.evaluate(()=>window.scrollTo(0,0));
  await fits();
  await p.click('.cwTop [href="#matrix"]');
  await p.selectOption('#cwGroup','10');
  assert.equal(await p.locator('#cwCompare tbody tr:visible').count(),12);
  await p.click('#cwClear');
  console.log('PASS all 118 rows, per-status counts, 12 fault keys, CSV header + 2 matching rows, empty state and mobile filter');
  for(const id of await p.locator('section').evaluateAll(nodes=>nodes.map(s=>s.id))){
   await p.locator('#'+id).scrollIntoViewIfNeeded();await fits();
  }
  assert.deepEqual(problems,[]);
  console.log('PASS 50 sections, 55 diagrams, 6 access scenarios, offline, search, anchors, Graph selector, records, 1366 and 390 widths');
}

async function main() {
  const browser = await chromium.launch({executablePath:process.env.CW_CHROME, headless:true});
  try {
    await inspect(browser);
  } finally {
    await browser.close();
  }
}
main().catch(error => {
  console.error(error);
  process.exitCode = 1;
});
