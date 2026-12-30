// Runs on a disposable local project and uses live chat & embedding quota.
const assert = require('node:assert/strict');
const {chromium} = require('playwright');
const tag = Date.now().toString(36);
const root = 'http://127.0.0.1:8186';
async function test(p) {
  const errors=[];
  p.on('pageerror',err=>errors.push(err.name));
  p.on('dialog',d=>d.accept());
  p.setDefaultTimeout(18000);
  const fill=(id,v)=>p.fill('#'+id,v);
  const click=id=>p.click('#'+id);
  const select=(id,v)=>p.selectOption('#'+id,v);
  const ready=selector=>p.waitForSelector(selector,{timeout:85000});
  await p.goto(root);
  await fill('token',process.env.CW_ADMIN_TOKEN);
  await click('login button');
  await ready('#nav');
  await click('nav [data-go=models]');
  const chat='chat-'+tag, embed='embed-'+tag, kb='manual-'+tag;
  for(const [key,kind] of [[chat,'CHAT'],[embed,'EMBEDDING']]){
    await click('newModel');
    await fill('modelKey',key);
    await fill('modelName','验证 '+key);
    await select('modelKind',kind);
    await select('provider',kind==='CHAT'?'chat':'embed');
    await click('modelForm .primary');
    await ready('#modelHistory button:text-is("探测")');
    await click('modelHistory button:text-is("探测")');
    await ready('#probeResult:text("OK")');
    console.log('PASS',kind,'probe');
  }
  await click('nav [data-go=kb]');
  await fill('kbKey',kb);
  await select('embeddingRef',embed+'@1');
  await fill('docKey','workflow');
  await fill('docTitle','测试流程');
  await fill('docText','模拟青禾工单的升级代号为 QH73，查询 WO-21 后应同时报告原始工单状态和升级代号。');
  await click('ingest button');
  await ready('#embeddingRef:disabled');
  assert.equal(await p.inputValue('#embeddingRef'),embed+'@1');
  await fill('query','青禾工单');
  await click('retrieve button');
  await ready('#hits p:text("QH73")');
  console.log('PASS knowledge pinned to embedding version');
  await click('nav [data-go=policies]');
  await ready('#policyForm');
  const policy='safe-'+tag;
  await fill('policyKey',policy);
  await fill('policyName','测试策略');
  await fill('attempts','2');
  await fill('threshold','3');
  await click('policyForm .primary');
  await ready('#policyHistory button');
  await click('nav [data-go=edit]');
  await ready('#edit');
  await fill('key','combo-'+tag);
  await fill('name','组合测试 '+tag);
  await select('mode','COMPOSED');
  await select('modelRef',chat+'@1');
  await p.check('#useKnowledge');
  await fill('knowledgeBase',kb);
  await p.check('.toolEnabled[value="lookup_ticket"]');
  await p.check('.toolRequired[value="lookup_ticket"]');
  await click('expandAll');
  await fill('inputNames','workOrderId');
  await fill('instructions','逐项回答。先调用 load_skill，再查询工单。列出升级代号和资料编号、实时服务状态和测试标签。');
  await fill('skill','保留工单服务返回的完整英文状态码，禁止缩写。');
  await fill('historyTurns','0');
  assert.equal(await p.isVisible('#historyChars'),false);
  await fill('historyTurns','2');
  await fill('historyChars','4000');
  await fill('toolCalls','2');
  await fill('timeoutSeconds','85');
  await select('policyRef',policy+'@1');
  await p.click('button[form=settings][value=publish]');
  await ready('#home');
  await p.locator('.card').filter({hasText:'组合测试 '+tag}).getByText('开始对话').click();
  const input=p.locator('[data-param="workOrderId"]');
  assert.equal(await input.evaluate(e=>e.required && !e.checkValidity()),true);
  await fillField('WO-21');
  assert.equal(await input.evaluate(e=>e.checkValidity()),true);
  console.log('PASS history / tool limits and required field');
  async function fillField(v){await p.fill('[data-param="workOrderId"]',v);}
  for(const [i,q] of ['本轮测试标签 RIVER-93，请在答复中保留它。','另附我上一轮给你的测试标签。'].entries()){
    await fill('message','按规范，先读取 Skill，查青禾工单 WO-21 实时状态和升级代号。'+q);
    await click('send');
    const answer=p.locator('.bubble:not(.mine)').nth(i);
    await answer.waitFor();
    await p.waitForSelector('#send:visible',{timeout:96000});
    const result=await answer.textContent();
    for(const token of ['QH73','CW_PENDING_375','RIVER-93','[1]'])assert.ok(result.includes(token),'missing '+token);
    assert.equal(await answer.locator('button').count(),1);
    const runId=(await p.textContent('#progress')).split(' · ')[1];
    const events=await p.request.get(root+'/v1/runs/'+runId+'/events',{headers:{Authorization:'Bearer '+process.env.CW_ADMIN_TOKEN}});
    const frames=(await events.text()).split('\n').filter(l=>l.startsWith('data: ')).map(l=>JSON.parse(l.slice(6)));
    assert.equal(frames.filter(f=>f.kind==='tool').length,2);
    assert.equal(frames.filter(f=>f.type==='answer.delta').length,1);
    console.log('PASS composed turn',i+1,'skill + MCP + citation + label');
  }
  const last=(await p.textContent('#progress')).split(' · ')[1];
  await click('nav [data-go=policies]');
  await ready('#policyForm');
  await fill('filterRun',last);
  await click('refreshDiagnostics');
  await ready('#attemptLog p:text("'+policy+'@1")');
  await p.waitForFunction(id=>[...document.querySelectorAll('#attemptLog p')].every(n=>n.textContent.includes(id)),last);
  const records=await p.locator('#attemptLog p').allTextContents();
  assert.ok(records.length>=2 && records.every(s=>s.includes('OK') && s.includes(chat+'@1')));
  await p.setViewportSize({width:390,height:844});
  assert.ok(await p.evaluate(()=>document.documentElement.scrollWidth<=window.innerWidth),'overflow policies');
  // Hold an older navigation until the newer one completes, without timing assumptions.
  let release;
  const gate=new Promise(resolve=>{release=resolve;});
  const started=p.waitForRequest('**/admin/policies/attempts');
  await p.route('**/admin/policies/attempts',async route=>{
    await gate;
    await route.continue();
  },{times:1});
  try {
    await click('toggleNav');
    await click('nav [data-go=policies]');
    await started;
    if(!await p.isVisible('#nav [data-go=models]'))await click('toggleNav');
    await click('nav [data-go=models]');
    await ready('#models');
  } finally { release(); }
  await p.waitForSelector('nav [data-go=policies]:enabled',{state:'attached'});
  assert.equal(await p.locator('main>section:visible').getAttribute('id'),'models');
  console.log('PASS late policy response cannot replace newer model page');
  for(const name of ['edit','models']){
    await click('toggleNav');
    await click('nav [data-go='+name+']');
    await ready('#'+name);
    assert.ok(await p.evaluate(()=>document.documentElement.scrollWidth<=window.innerWidth),'overflow '+name);
  }
  console.log('PASS bound policy + attempt history + mobile editor layout');
  assert.deepEqual(errors,[]);
}
(async()=>{
  const b=await chromium.launch({executablePath:process.env.CW_CHROME,headless:true});
  const p=await b.newPage({viewport:{width:1320,height:900}});
  try { await test(p); }
  catch (err) {
    console.error(err.name,err.message.split('Call log:')[0].replaceAll(process.env.CW_ADMIN_TOKEN,'***'),
      await p.textContent('#notice'),await p.textContent('#probeResult'));
    process.exitCode=1;
  } finally { await b.close(); }
})();
