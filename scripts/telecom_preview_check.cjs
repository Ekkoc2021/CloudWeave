'use strict';
// Opt-in local E2E. Performs one approved read and consumes real model quota.
const {chromium}=require('playwright');
const assert=require('node:assert/strict');
const url='http://127.0.0.1:8186/';
const agent='telco-line-desk';
const tool='telco_lookup_ticket';
const sample='请查询专线工单进度，说明故障通报时限和下一步建议。';
const ticketNo=process.argv[2]||'WO-2026-001';
const expected={'WO-2026-001':'全阻','WO-2026-002':'丢包','WO-2026-003':'观察'};
let phase='login';
const errors=[];
async function calls(){
  const r=await fetch('http://127.0.0.1:18293/health',{redirect:'error'});
  const data=await r.json();assert.equal(data.service,'synthetic-line');
  return data.calls;
}
async function open(browser,key){
  const p=await browser.newPage({viewport:{width:1440,height:960}});
  p.setDefaultTimeout(12000);
  p.on('pageerror',e=>errors.push(e.name));
  p.on('response',r=>{if(!r.ok()&&r.status()!==409)console.log('status',r.status(),new URL(r.url()).pathname);});
  p.on('dialog',async d=>{
    if(d.type()==='confirm'&&/提交|同意/.test(d.message()))await d.accept();else await d.dismiss();
  });
  const response=await p.goto(url);
  assert.equal(p.url(),url);assert.equal(response.status(),200);
  await p.fill('#token',key);await p.click('#login button');await p.waitForSelector('#home');
  return p;
}
async function fits(p){
  assert.ok(await p.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'horizontal scroll');
}
async function shot(p,name){
  if(process.env.CW_UI_SHOTS)await p.screenshot({path:process.env.CW_UI_SHOTS+'/'+name+'.png'});
}
(async()=>{
  if(!expected[ticketNo])throw Error('Only allowlisted synthetic cases');
  const browser=await chromium.launch({headless:true,executablePath:process.env.CW_CHROME});
  try{
    const p=await open(browser,process.env.CW_ADMIN_TOKEN);
    const q=await open(browser,process.env.CW_REVIEW_TOKEN);
    const card=p.locator('#cards .card').filter({hasText:agent});
    phase='copy draft';
    await card.locator('.cloneDraft').click();
    await p.waitForSelector('#settings');
    assert.match(await p.inputValue('#key'),/^agent-[0-9a-f]{8}$/);
    const model=await p.inputValue('#modelRef');
    assert.match(model,/^line-chat@[12]$/);
    const thinking=model==='line-chat@2';
    assert.equal(await p.inputValue('#knowledgeBase'),'telco-line-guide');
    assert.equal(await p.inputValue('#inputNames'),'workOrderId');
    assert.equal(await p.inputValue('#ruleList select'),'SINGLE');
    assert.ok(await p.isChecked('.toolRequired[value='+tool+']'));
    const plan=await p.evaluate(()=>toolRules.prepare());
    assert.equal(plan.expectedRevision,0);assert.deepEqual(plan.rules,[{tool,mode:'SINGLE'}]);
    await p.fill('#testMessage',sample);
    await p.locator('#debugParams').evaluate(node=>node.open=true);
    await p.fill('#testInputs',JSON.stringify({workOrderId:ticketNo}));
    await p.click('#studioPreview');
    await p.locator('#studioStatus').filter({hasText:'预检通过'}).waitFor();
    await shot(p,'copy');
    console.log('PASS copied configuration with fresh approval policy and preflight');
    await p.reload();
    if(await p.isVisible('#login')){
      await p.fill('#token',process.env.CW_ADMIN_TOKEN);
      await p.click('#login button');
    }
    await p.waitForSelector('#home');await shot(p,'home');
    phase='request';const before=await calls();
    await card.getByRole('button',{name:'开始对话'}).click();
    await p.fill('#fields input',ticketNo);await p.fill('#message',sample);
    const posted=p.waitForResponse(r=>r.url().endsWith('/'+agent+'/tool-approvals')&&r.request().method()==='POST');
    await p.click('#send');
    const receipt=await (await posted).json();
    await p.waitForSelector('#chatApproval strong');
    assert.equal(receipt.status,'PENDING');assert.equal(receipt.requester,'maintainer');
    assert.deepEqual(receipt.tools.map(x=>[x.tool,x.object]),[[tool,ticketNo]]);
    assert.match(await p.innerText('#chatApproval'),/等待复核/);
    assert.equal(await calls(),before);
    phase='review';
    await q.click('#nav [data-go=reviews]');await q.click('[data-tab=call]');
    const ticket=q.locator('.approvalItem').filter({hasText:receipt.id});
    await ticket.waitFor();await ticket.locator('textarea').fill('已核对合成专线工单号，仅允许本次只读查证。');
    await q.setViewportSize({width:390,height:844});await fits(q);await shot(q,'review');
    await ticket.getByRole('button',{name:'同意调用'}).click();await ticket.waitFor({state:'hidden'});
    await p.getByRole('button',{name:'刷新审批状态'}).click();
    await p.getByRole('button',{name:'执行已批准的请求'}).waitFor();
    assert.equal(await calls(),before);
    console.log('PASS independent approval, calls before execution',before);
    phase='execution';
    // Observe only counts and timestamps. Never print or screenshot provider deltas.
    if(thinking)await p.evaluate(()=>{
      const indicator={batches:0,first:null};
      window.previewMetrics=indicator;
      const observer=new MutationObserver(changes=>{
        for(const c of changes){
          if(!c.target.classList?.contains('thinkingText'))continue;
          indicator.batches++;
          if(indicator.first===null)indicator.first=performance.now()-begin;
          if(document.querySelector('.runProgress')?.dataset.state==='active')indicator.live=true;
        }
      });
      const begin=performance.now();
      observer.observe(document.querySelector('#thread'),{childList:true,subtree:true});
    });
    const start=Date.now();
    await p.getByRole('button',{name:'执行已批准的请求'}).click();
    const timeline=p.locator('.runProgress');await timeline.waitFor();
    await p.locator('.runProgress:not([data-state=active])').waitFor({timeout:105000});
    const elapsed=Date.now()-start;
    await p.locator('.runProgress small').filter({hasText:'各步'}).waitFor();
    const trace=await timeline.innerText();
    const answer=await p.locator('#thread .bubble:not(.mine)').innerText();
    console.log('state',await timeline.getAttribute('data-state'),'elapsed ms',elapsed,'calls',await calls()-before,'timeline',trace.slice(0,300));
    if(!(await timeline.getAttribute('data-state')==='completed'))console.log('error',answer.slice(0,68));
    if(!thinking)await shot(p,'answer');
    assert.equal(await timeline.getAttribute('data-state'),'completed');
    assert.equal(await calls()-before,1);
    assert.ok(trace.includes('调用已获授权')&&trace.includes('工具已返回 · '+tool)&&trace.includes('检索知识库'));
    assert.ok(answer.includes(ticketNo)&&answer.includes(expected[ticketNo])&&answer.includes('LAB-')&&answer.includes('[1]'));
    const runId=(await p.innerText('#progress')).split(' · ')[1];
    let groups;
    if(thinking){
      phase='provider stream';
      const panel=p.locator('.modelThinking');
      const metrics=await p.evaluate(()=>window.previewMetrics);
      groups=await panel.locator('.thinkingText').count();
      // Providers may emit public reasoning for only some model calls. Compare
      // each visible group with the authorized result without logging its text.
      const response=await p.request.get(url+'v1/runs/'+runId+'/result',{
        headers:{Authorization:'Bearer '+process.env.CW_ADMIN_TOKEN},maxRedirects:0
      });
      assert.equal(response.status(),200);
      const result=await response.json();
      assert.equal(result.run.runId,runId);
      assert.ok(!result.reasoningIncomplete);
      const expectedGroups=new Set(result.reasoning.filter(item=>item.text).map(item=>item.step));
      assert.equal(groups,expectedGroups.size);
      console.log('provider segments',groups,'DOM batches',metrics.batches,'first ms',Math.round(metrics.first),'live',!!metrics.live);
      assert.ok(metrics.live&&metrics.batches>1&&groups>0);
      assert.equal(await panel.evaluate(n=>n.open),false);
      await panel.locator('summary').click();assert.equal(await panel.evaluate(n=>n.open),true);
      await timeline.locator('summary').click();
      assert.equal(await panel.evaluate(n=>n.open),true);
      assert.ok(await panel.locator('.thinkingText').evaluateAll(xs=>xs.every(x=>x.childElementCount===0&&x.textContent.length>0)));
      await panel.locator('summary').click();
      assert.equal(await panel.evaluate(n=>n.open),false);
      assert.equal(await timeline.evaluate(n=>n.open),false);
      console.log('PASS model and Agent panels collapse independently');
    }else assert.equal(await p.locator('.modelThinking:visible').count(),0);
    await p.setViewportSize({width:390,height:844});await fits(p);if(!thinking)await shot(p,'phone');
    assert.equal(await p.locator('#compose').evaluate(n=>getComputedStyle(n).position),'static');
    await p.locator('#thread .bubble button').first().click();
    await p.waitForSelector('#source[open]');assert.ok((await p.innerText('#excerpt')).includes('演练制度'));
    if(thinking){
      phase='studio replay';
      await p.keyboard.press('Escape');
      await p.setViewportSize({width:1440,height:960});
      await p.click('#nav [data-go=home]');
      await card.getByRole('button',{name:'编辑',exact:true}).click();
      await p.waitForSelector('#settings');
      await p.locator('#debugHistory').evaluate(n=>n.open=true);
      await p.fill('#studioRunId',runId);
      await p.click('#studioReplay');
      await p.locator('#studioThinking .modelThinking[data-state=settled]').waitFor();
      assert.equal(await p.locator('#studioThinking .thinkingText').count(),groups);
      assert.equal(await calls()-before,1);
      await p.click('#nav [data-go=models]');
      await p.locator('#modelList button').filter({hasText:'line-chat@2'}).first().click();
      assert.ok(await p.isChecked('#modelThinking'));
      await p.uncheck('#modelStreaming');
      assert.ok(await p.isDisabled('#modelThinking'));
      assert.ok(!(await p.isChecked('#modelThinking')));
      console.log('PASS studio replay and profile switch');
    }
    assert.deepEqual(errors,[]);console.log('PASS real response '+ticketNo+', one read, matching issue, receipt, openable source and mobile width');
  }finally{await browser.close();}
})().catch(e=>{console.error('FAIL',phase,e.name,e.message.split('\n')[0].slice(0,120));process.exitCode=1;});
