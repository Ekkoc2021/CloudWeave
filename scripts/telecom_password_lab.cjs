'use strict';
// Only the explicit --execute-synthetic test submits, approves and runs a synthetic read.
// Default mode opens the three workspaces and stops at the editable form.
const {chromium}=require('playwright');
const assert=require('node:assert/strict');
const origin='http://127.0.0.1:8186/';
const project='line-a', agent='telco-line-desk';
const mode=process.argv[2]||'--open';
const execute=mode==='--execute-synthetic';
const visible=mode==='--open';
const workOrder=execute?'WO-2026-001':'WO-2026-002';
const sample='请查询专线工单进度，说明故障通报时限和下一步建议。';
const accounts={
  'platform-admin':process.env.CW_PLATFORM_PASSWORD,
  'line-seat':process.env.CW_SEAT_PASSWORD,
  'line-reviewer':process.env.CW_APPROVER_PASSWORD,
  'line-trainee':process.env.CW_TRAINEE_PASSWORD
};
const button=(where,name)=>where.getByRole('button',{name,exact:true});
const errors=[];
const portals=[];
let phase='initialization';
function watch(p){
  p.setDefaultTimeout(15000);
  p.on('pageerror',err=>errors.push(err.name));
  p.on('response',r=>{
    if(!r.ok()&&r.status()!==409&&r.status()!==304)
      console.log('HTTP',r.status(),new URL(r.url()).pathname);
  });
}
async function login(browser,name){
  const context=await browser.newContext({viewport:visible?null:{width:1440,height:940},serviceWorkers:'block'});
  context.on('page',watch);
  const p=await context.newPage();
  const response=await p.goto(origin);
  assert.equal(p.url(),origin);
  assert.equal(response.status(),200);
  const form=p.locator('#idSignIn');
  await form.locator('[name=username]').fill(name);
  await form.locator('[name=password]').fill(accounts[name]);
  await form.locator('button.primary').click();
  await p.waitForSelector('#idPortal');
  portals.push(p);
  await p.evaluate(n=>{document.title=n+' · 身份中心';},name);
  return p;
}

async function grant(admin){
  const trainee=admin.locator('#idPortal tbody tr').filter({hasText:'line-trainee'});
  await trainee.waitFor();
  await button(admin.locator('#idPortal tbody tr').filter({hasText:'line-seat'}),'授权').click();
  const form=admin.locator('#idPortal dialog[open]');
  await form.locator('[name=project]').selectOption(project);
  assert.equal(await form.locator('[name=username]').inputValue(),'line-seat');
  assert.equal(await form.locator('[name=role]').inputValue(),'VIEWER');
  await form.locator('[name=role]').selectOption('line-operator');
  assert.match(await form.innerText(),/工具对象 3 项/);
  const actual=admin.waitForResponse(r=>r.url()===origin+'identity/admin/grant');
  await button(form,'保存授权').click();
  assert.equal((await actual).status(),200);
  await form.waitFor({state:'hidden'});
  console.log('PASS super admin granted line-operator to line-seat via member editor');
}

async function workspace(browser,name,section){
  const p=await login(browser,name);
  const launch=p.locator('#idPortal [data-project="line-a"]');
  await launch.waitFor();
  assert.equal(await p.locator('#idPortal [data-project]').count(),1);
  if(name==='line-reviewer')assert.match(await p.innerText('#idPortal'),/审批身份已绑定/);
  const work=p.waitForEvent('popup');
  await launch.click();
  const w=await work;
  await w.waitForSelector(section);
  await w.waitForSelector('#topline .id-return');
  assert.equal(w.url(),origin);
  if(execute)w.on('dialog',async d=>{
    if(d.type()==='confirm'&&/提交|同意/.test(d.message()))await d.accept();
    else await d.dismiss();
  });
  return w;
}
async function calls(){
  const r=await fetch('http://127.0.0.1:18293/health',{redirect:'error'});
  const data=await r.json();
  assert.equal(data.service,'synthetic-line');
  return data.calls;
}

async function run(p,q){
  phase='submit';
  const before=await calls();
  const posted=p.waitForResponse(r=>r.url()===origin+'v1/agents/'+agent+'/tool-approvals'&&r.request().method()==='POST');
  await p.click('#send');
  const receipt=await (await posted).json();
  assert.equal(receipt.status,'PENDING');
  assert.equal(receipt.requester,'u.line-seat');
  assert.deepEqual(receipt.tools.map(x=>[x.tool,x.object]),[['telco_lookup_ticket',workOrder]]);
  await p.waitForSelector('#chatApproval strong');
  assert.equal(await calls(),before);
  phase='review';
  await button(q,'刷新').click();
  const ticket=q.locator('.approvalItem').filter({hasText:receipt.id});
  await ticket.waitFor();
  assert.match(await ticket.innerText(),/u\.line-seat/);
  assert.ok((await ticket.innerText()).includes(workOrder));
  await q.setViewportSize({width:390,height:844});
  assert.ok(await q.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
  await ticket.locator('textarea').fill('已核对合成演练工单，本次仅限只读查证。');
  await button(ticket,'同意调用').click();
  await ticket.waitFor({state:'hidden'});
  await button(p,'刷新审批状态').click();
  const authorized=button(p,'执行已批准的请求');
  await authorized.waitFor();
  assert.equal(await calls(),before);
  console.log('PASS pending to approved, zero pre-execution calls, mobile review');
  phase='execution';
  const begin=Date.now();
  await authorized.click();
  const timeline=p.locator('.runProgress');
  await timeline.waitFor();
  await p.locator('.runProgress:not([data-state=active])').waitFor({timeout:110000});
  assert.equal(await timeline.getAttribute('data-state'),'completed');
  assert.equal(await calls()-before,1);
  const elapsed=Date.now()-begin;
  const trace=await timeline.innerText();
  const answer=await p.locator('#thread .bubble:not(.mine)').innerText();
  console.log('execution ms',elapsed,'MCP delta',await calls()-before);
  assert.ok(['调用已获授权','工具已返回 · telco_lookup_ticket','检索知识库'].every(x=>trace.includes(x)));
  assert.ok([workOrder,'全阻','LAB-','[1]'].every(x=>answer.includes(x)));
  phase='history';
  await q.click('[data-tab=history]');
  const row=q.locator('.approvalItem').filter({hasText:receipt.id});
  await row.waitFor();
  assert.match(await row.innerText(),/line-reviewer/);
  console.log('PASS real provider, reference, WO-2026-001, receipt, reviewer audit');
}

(async()=>{
  assert.equal(process.env.CW_LINE_LAB,'synthetic');
  assert.equal(process.env.CW_TEST_URL+'/',origin);
  assert.ok(['--grant-seat','--check','--execute-synthetic','--open'].includes(mode));
  const chrome=process.env.CW_CHROME;
  for(const key of Object.keys(process.env))if(key.startsWith('CW_'))delete process.env[key];
  const browser=await chromium.launch({headless:!visible,chromiumSandbox:true,executablePath:chrome,
    args:visible?['--start-maximized']:[]});
  let leaveOpen=false;
  try{
    phase='super admin';
    const a=await login(browser,'platform-admin');
    await a.click('[data-page=accounts]');
    await button(a,'新增成员').waitFor();
    if(mode==='--grant-seat'){
      phase='unassigned before grant';
      for(const name of ['line-trainee','line-seat']){
        const unassigned=await login(browser,name);
        await unassigned.getByText('还没有可进入的项目').waitFor();
      }
      phase='grant';
      return await grant(a);
    }
    if(!visible){
      for(const [name,key] of [['line-seat','line-operator'],['line-reviewer','line-auditor']]){
        await button(a.locator('#idPortal tbody tr').filter({hasText:name}),'授权').click();
        const form=a.locator('#idPortal dialog[open]');
        await form.locator('[name=project]').selectOption(project);
        assert.equal(await form.locator('[name=role]').inputValue(),key);
        if(name==='line-reviewer')assert.equal(await form.locator('[name=role] option').count(),1);
        await button(form,'取消').click();
      }
    }
    await a.click('[data-page=roles]');
    await a.locator('#idPortal tbody tr').filter({hasText:'已绑定 · line-reviewer'}).waitFor();
    await a.locator('#idPortal tbody tr').filter({hasText:'line-seat'}).waitFor();
    await a.evaluate(()=>{document.title='1 · 超级管理员 · 角色与授权';});
    phase='seat';
    const p=await workspace(browser,'line-seat','#home');
    assert.equal(await p.locator('#cards .card').count(),1);
    const card=p.locator('#cards .card').filter({hasText:agent});
    await button(card,'开始对话').click();
    await p.fill('#fields input',workOrder);
    await p.fill('#message',sample);
    await p.evaluate(()=>{document.title='2 · 专线坐席 · 发起与执行';});
    phase='reviewer';
    const q=await workspace(browser,'line-reviewer','#reviews');
    assert.equal(await q.innerText('#reviewTitle'),'工具调用待审');
    assert.equal(await q.locator('#nav [data-go]:visible').count(),1);
    assert.equal(await q.locator('#reviewTabs button:visible').count(),2);
    assert.doesNotMatch(await q.innerText('#reviewRows'),/读取失败/);
    await q.evaluate(()=>{document.title='3 · 独立审批人 · 调用待审';});
    console.log('PASS isolated admin, operator and reviewer windows');
    if(execute)await run(p,q);
    assert.equal(errors.length,0);
    if(visible){
      await p.bringToFront();
      leaveOpen=true;
    }
  }finally{
    if(!leaveOpen){
      await Promise.allSettled(portals.map(async page=>{
        await button(page,'退出登录').first().click({timeout:3000});
        await page.waitForSelector('#idSignIn',{timeout:3000});
      }));
      await browser.close();
    }
  }
})().catch(err=>{
  // Do not dump Playwright call logs with filled secrets or model content.
  const line=err.stack?.match(/telecom_password_lab\.cjs:(\d+)/)?.[1]||'unknown';
  console.log('STOP',phase,err.name,line);
  process.exitCode=1;
});
