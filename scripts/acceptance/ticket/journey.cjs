'use strict';
// Disposable line-c lab. The fixtures serve local synthetic tickets and model responses only.
const assert = require('node:assert/strict');
const {chromium} = require('playwright');
const {CW_TEST_URL:origin, CW_SOAK:scope, CW_ADMIN_TOKEN:owner, CW_CHROME:chrome,
  CW_UI_SHOTS:shots, CW_PLATFORM_PASSWORD:root, CW_SEAT_PASSWORD:seat,
  CW_APPROVER_PASSWORD:review, CW_TRAINEE_PASSWORD:trainee} = process.env;
const project='line-c', agent='telco-line-desk', app='/admin/agents/'+agent;
const tool='telco_lookup_ticket', kb='telco-line-guide', model='line-chat@1';
const route={'WO-2026-001':['全阻','15 分钟'], 'WO-2026-002':['丢包','30 分钟'],
  'WO-2026-003':['观察','客户确认']};
const roles={'platform-admin':root,'line-seat':seat,'line-reviewer':review,'line-trainee':trainee};
const mode=process.argv[2];
const errors=[];
let phase='precheck';

async function get(path){
  const res=await fetch(origin+path,{headers:{Authorization:'Bearer '+owner},redirect:'error'});
  assert.equal(res.status,200,path);
  return res.json();
}

async function counts(){
  const res=await fetch('http://127.0.0.1:58982/health',{redirect:'error'});
  const mcp=await res.json();
  assert.equal(mcp.service,'synthetic-line');
  const provider=await (await fetch('http://127.0.0.1:58981/counts',{redirect:'error'})).json();
  return {calls:mcp.calls, decisions:provider.decisions||0, grounded:provider.grounded||0};
}

async function enter(browser){
  const ctx=await browser.newContext({viewport:{width:1440,height:950},serviceWorkers:'block'});
  ctx.setDefaultTimeout(14000);
  await ctx.route('**/*',route=>new URL(route.request().url()).origin===origin
    ? route.continue() : route.abort());
  ctx.on('page',p=>{
    p.on('pageerror',err=>errors.push(err.name));
    p.on('response',r=>{
      if(r.status()>=400&&!(r.status()===409&&r.url()===origin+'/v1/agents/'+agent+'/runs'))
        errors.push(r.status()+' '+new URL(r.url()).pathname);
    });
    p.on('dialog',d=>d.type()==='confirm'&&/发布|提交|同意|驳回|拒绝|授权/.test(d.message()) ? d.accept() : d.dismiss());
  });
  const p=await ctx.newPage();
  assert.equal((await p.goto(origin)).status(),200);
  return p;
}
async function shot(p,name){
  if(!shots) return;
  const visible=await p.locator('body').innerText();
  const credentials=[owner,...Object.values(roles)].filter(Boolean);
  assert.ok(credentials.every(secret=>!visible.includes(secret)));
  assert.ok(!/cw8_[a-z]_[\w-]{43}/.test(visible));
  await p.screenshot({path:shots+'/'+name+'.png',mask:[p.locator('#token:visible,input[type=password]:visible')]});
}

async function guide(browser){
  phase='quick draft';
  const before=await counts();
  const p=await enter(browser);
  await p.fill('#token',owner);
  await p.click('#login button');
  await p.waitForSelector('#home');
  await p.fill('#quickPrompt','每轮调用一次 telco_lookup_ticket，原样传入本轮 workOrderId。仅据回执和对应的手册编号回答。');
  await p.click('#guideNew');
  await p.click('#gdModeCOMPOSED');
  await p.fill('#gdName','专线工单助手');
  await p.fill('#gdKey',agent);
  await p.click('#gdNext');
  await p.locator('#guided input[value="'+tool+'"]').check();
  await p.selectOption('#gdModel',model);
  await p.selectOption('#gdKb',kb);
  await p.selectOption('#gdApproval','SINGLE');
  const param=p.locator('#guided input[data-field=workOrderId]');
  assert.ok(await param.evaluate(el=>el.required));
  await param.fill('WO-2026-001');
  await shot(p,'01-quick');
  await p.click('#gdNext');
  await p.waitForSelector('#gdExpert');
  await shot(p,'02-preview');
  await p.click('#gdNext');
  await p.waitForSelector('#edit:not([hidden]) #key[readonly]');
  const draft=await get(app);
  assert.ok(draft.revision===1&&!draft.activeId);
  assert.equal(draft.spec.mode,'COMPOSED');
  assert.equal(draft.spec.modelRef,model);
  assert.equal(draft.spec.knowledgeBase,kb);
  assert.deepEqual(draft.spec.requiredTools,[tool]);
  assert.deepEqual(draft.spec.inputNames,['workOrderId']);
  assert.deepEqual((await get(app+'/tool-policy')).rules,[{tool,mode:'SINGLE'}]);
  console.log('PASS real quick draft, API-verified RAG + single approval + mandatory tool + model + form');
  phase='publish';
  await p.click('button[form=settings][value=publish]');
  await p.waitForSelector('#home');
  await p.locator('#cards .card').filter({hasText:agent}).waitFor();
  const published=await get(app);
  assert.ok(published.activeId&&published.deploymentVersion===1);
  assert.deepEqual(await counts(),before);
  await shot(p,'03-published');
  console.log('PASS public release',published.deploymentVersion,'zero tool and chat calls on preview/draft/publish');
  await p.context().close();
}

const button=(ctx,name)=>ctx.getByRole('button',{name,exact:true});

async function login(browser,name){
  const p=await enter(browser);
  const f=p.locator('#idSignIn');
  await f.locator('[name=username]').fill(name);
  await f.locator('[name=password]').fill(roles[name]);
  await f.locator('button.primary').click();
  await p.waitForSelector('#idPortal');
  return p;
}

async function exit(p){
  await button(p,'退出登录').first().click();
  await p.waitForSelector('#idSignIn');
  await p.context().close();
}

async function grant(browser){
  phase='unassigned member';
  for(const name of ['line-seat','line-trainee']){
    const p=await login(browser,name);
    await p.getByText('还没有可进入的项目').waitFor();
    await exit(p);
  }
  phase='assign operator';
  const p=await login(browser,'platform-admin');
  await p.click('[data-page=accounts]');
  await button(p.locator('#idPortal tbody tr').filter({hasText:'line-seat'}),'授权').click();
  const form=p.locator('#idPortal dialog[open]');
  await form.locator('[name=project]').selectOption(project);
  assert.equal(await form.locator('[name=username]').inputValue(),'line-seat');
  await form.locator('[name=role]').selectOption('line-operator');
  assert.match(await form.innerText(),/工具对象 3 项/);
  await shot(p,'04-grant');
  const posted=p.waitForResponse(r=>r.url()===origin+'/identity/admin/grant');
  await button(form,'保存授权').click();
  assert.equal((await posted).status(),200);
  await form.waitFor({state:'hidden'});
  await exit(p);
  console.log('PASS initially unassigned trainee and operator, UI operator grant');
}

async function workspace(browser,user,selector){
  const p=await login(browser,user);
  const launch=p.locator('#idPortal [data-project="'+project+'"]');
  await launch.waitFor();
  assert.equal(await p.locator('#idPortal [data-project]').count(),1);
  if(user==='line-reviewer') assert.match(await p.innerText('#idPortal'),/审批身份已绑定/);
  const popup=p.waitForEvent('popup');
  await launch.click();
  const desk=await popup;
  await desk.waitForSelector(selector);
  await desk.waitForSelector('#topline .id-return');
  return {p,desk};
}

async function run(browser,id){
  phase='operator/reviewer access';
  const a=await workspace(browser,'line-seat','#home');
  const b=await workspace(browser,'line-reviewer','#reviews');
  const p=a.desk, q=b.desk;
  assert.equal(await p.locator('#cards .card').count(),1);
  assert.ok(!await p.isVisible('#guideNew'));
  assert.equal(await q.locator('#nav [data-go]:visible').count(),1);
  assert.equal(await q.innerText('#reviewTitle'),'工具调用待审');
  const card=p.locator('#cards .card').filter({hasText:agent});
  await button(card,'开始对话').click();
  await p.fill('#fields input',id);
  await p.fill('#message','请查询专线工单进度，说明故障通报时限和下一步建议。');
  phase='approval request';
  const before=await counts();
  const posted=p.waitForResponse(r=>r.url()===origin+'/v1/agents/'+agent+'/tool-approvals'&&r.request().method()==='POST');
  const denied=p.waitForResponse(r=>r.url()===origin+'/v1/agents/'+agent+'/runs'&&r.request().method()==='POST');
  await p.click('#send');
  const gate=await denied;
  assert.equal(gate.status(),409);
  assert.equal((await gate.json()).code,'TOOL_APPROVAL_REQUIRED');
  const approval=await (await posted).json();
  assert.equal(approval.status,'PENDING');
  assert.equal(approval.requester,'u.line-seat');
  assert.deepEqual(approval.tools.map(x=>[x.tool,x.object]),[[tool,id]]);
  await p.waitForSelector('#chatApproval strong');
  assert.deepEqual(await counts(),before);
  await shot(p,id+'-pending');
  phase='review';
  await button(q,'刷新').click();
  const ticket=q.locator('.approvalItem').filter({hasText:approval.id});
  await ticket.waitFor();
  assert.match(await ticket.innerText(),/u\.line-seat/);
  assert.ok((await ticket.innerText()).includes(id));
  await q.setViewportSize({width:390,height:844});
  assert.ok(await q.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
  await ticket.locator('textarea').fill('已核对合成演练工单，本次仅限只读查证。');
  await shot(q,id+'-review');
  await button(ticket,'同意调用').click();
  await ticket.waitFor({state:'hidden'});
  await button(p,'刷新审批状态').click();
  const authorized=button(p,'执行已批准的请求');
  await authorized.waitFor();
  assert.deepEqual(await counts(),before);
  phase='approved execution';
  // Hold the real trace until a human-like scroll has moved the viewport to the header.
  const readEarlier=id==='WO-2026-003';
  let release;
  if(readEarlier){
    const wait=new Promise(resolve=>{ release=resolve; });
    await p.route('**/v1/runs/*/trace',async route=>{
      await wait;
      await route.continue();
    },{times:1});
  }
  const start=Date.now();
  await authorized.click();
  const timeline=p.locator('.runProgress');
  await timeline.waitFor();
  await p.locator('.runProgress:not([data-state=active])').waitFor({timeout:75000});
  if(readEarlier){
    assert.ok(await p.evaluate(()=>scrollY>60));
    await p.mouse.move(400,240);
    await p.mouse.wheel(0,-1700);
    await p.waitForFunction(()=>scrollY===0);
    release();
  }
  await p.locator('.runProgress small').filter({hasText:'各步'}).waitFor();
  if(readEarlier){
    assert.equal(await p.evaluate(()=>scrollY),0);
    console.log('PASS delayed trace preserved manual scroll');
    await p.mouse.wheel(0,1700);
    await p.waitForFunction(()=>scrollY+innerHeight>=document.documentElement.scrollHeight-2);
  }
  const visible=await p.locator('#thread .bubble button').first().evaluate(button=>{
    const box=button.getBoundingClientRect();
    const composer=document.getElementById('compose').getBoundingClientRect();
    return {top:box.top,bottom:box.bottom,limit:Math.min(innerHeight,composer.top),
      hit:button.contains(document.elementFromPoint(box.x+box.width/2,box.y+box.height/2))};
  });
  console.log('source layout',JSON.stringify(visible));
  await shot(p,id+'-answer');
  assert.ok(visible.hit&&visible.top>=0&&visible.bottom<=visible.limit);
  const ms=Date.now()-start;
  const after=await counts();
  console.log('MCP',id,JSON.stringify({before,after,ms}));
  assert.equal(await timeline.getAttribute('data-state'),'completed');
  for(const key of ['calls','decisions','grounded']) assert.equal(after[key]-before[key],1,key);
  const trace=await timeline.innerText();
  assert.ok(['调用已获授权','工具已返回 · '+tool,'检索知识库'].every(x=>trace.includes(x)));
  const answer=await p.locator('#thread .bubble:not(.mine)').innerText();
  const receipt='LAB-'+String(after.calls).padStart(5,'0');
  assert.ok([id,receipt,...route[id]].every(x=>answer.includes(x)));
  assert.match(answer,/\[\d+\]/);
  const runId=(await p.innerText('#progress')).split(' · ')[1];
  phase='open evidence';
  await p.setViewportSize({width:390,height:844});
  assert.ok(await p.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
  await p.locator('#thread .bubble button').first().click();
  await p.waitForSelector('#source[open]');
  const evidence=await p.innerText('#excerpt');
  assert.ok(evidence.includes('演练制度')&&evidence.includes(route[id][1]));
  await shot(p,id+'-source');
  phase='history';
  await q.click('[data-tab=history]');
  const row=q.locator('.approvalItem').filter({hasText:approval.id});
  await row.waitFor();
  assert.match(await row.innerText(),/line-reviewer/);
  assert.deepEqual(await counts(),after);
  await shot(q,id+'-history');
  await exit(a.p);
  await exit(b.p);
  for(const key of [approval.id,runId]) assert.match(key,/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/);
  console.log('PASS',JSON.stringify({id,approval:approval.id,runId,receipt,ms}));
}

(async()=>{
  assert.equal(scope,'isolated');
  assert.equal(process.env.CW_LINE_LAB,'synthetic');
  assert.ok(/^http:\/\/127\.0\.0\.1:[1-9]\d{0,4}$/.test(origin));
  assert.equal((await get('/v1/me')).project,project);
  assert.equal((await get('/v1/me')).role,'OWNER');
  assert.ok(['guide','grant',...Object.keys(route)].includes(mode));
  const models=await get('/admin/models');
  for(const [key,alias,name] of [['line-chat','telchat','ticket-lab'],['line-embed','telvec','ticket-vector']]){
    const row=models.find(m=>m.key===key&&m.revision===1);
    assert.ok(row?.enabled&&row.config.provider===alias&&row.config.model===name);
  }
  if(mode!=='guide'){
    const live=await get(app);
    assert.ok(live.activeId&&live.deploymentVersion===1);
    assert.equal(live.spec.mode,'COMPOSED');
    assert.equal(live.spec.modelRef,model);
    assert.equal(live.spec.knowledgeBase,kb);
    assert.deepEqual(live.spec.tools,[tool]);
    assert.deepEqual((await get(app+'/tool-policy')).rules,[{tool,mode:'SINGLE'}]);
  }
  for(const key of Object.keys(process.env)) if(key.startsWith('CW_')) delete process.env[key];
  const browser=await chromium.launch({headless:true,executablePath:chrome,chromiumSandbox:true});
  try{
    if(mode==='guide') await guide(browser);
    else if(mode==='grant') await grant(browser);
    else await run(browser,mode);
    assert.deepEqual(errors,[]);
  }finally{await browser.close();}
  console.log("CW_JOURNEY_COMPLETE", mode);
})().catch(e=>{
  const line=e.stack?.match(/journey\.cjs:(\d+)/)?.[1]||'unknown';
  console.error('STOP',phase,e.name,line);
  process.exitCode=1;
});
