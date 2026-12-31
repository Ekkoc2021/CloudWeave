'use strict';
// Empty isolated DB, test-resilience.json and the loopback MCP fixture. Never a shared preview.
// The test requests an approval without executing any model or remote business operation.
const {chromium}=require('playwright');
const {randomBytes}=require('node:crypto');
const assert=require('node:assert/strict');
const {CW_TEST_URL:base,CW_SOAK:mode,CW_SETUP_TOKEN:setup,CW_ADMIN_TOKEN:owner,CW_CHROME:chrome}=process.env;
const project='line-a',suffix=randomBytes(4).toString('hex'),agent='ops-ui-'+suffix;
const password=()=>randomBytes(24).toString('base64url');
const root={username:'ops-root-'+suffix,password:password()};
const first={username:'ops-day-'+suffix,password:password()};
const second={username:'ops-night-'+suffix,password:password()};
const problems=[];
let stage='setup';

async function request(path,data,auth,method=data?'POST':'GET'){
  const response=await fetch(base+path,{method,redirect:'error',
    headers:{'Content-Type':'application/json',...(auth?{Authorization:'Bearer '+auth}:{})},
    body:data?JSON.stringify(data):undefined});
  if(!response.ok)throw Error('HTTP '+path+' '+response.status);
  return response.status===204?null:response.json();
}
async function seed(){
  assert.ok(base==='http://127.0.0.1:18357'&&mode==='isolated'&&setup&&owner&&chrome);
  const info=await request('/identity/status');
  assert.ok(!info.initialized&&info.setupEnabled);
  assert.equal((await request('/v1/me',null,owner)).project,project);
  assert.ok((await request('/admin/tools',null,owner)).includes('lookup_ticket'));
  await request('/identity/setup',{setupToken:setup,displayName:'演练管理员',...root});
  const session=(await request('/identity/login',root)).token;
  const save=(kind,data)=>request('/identity/admin/'+kind,{...data,version:0},session);
  const config={name:'no-tool',provider:'lab',model:'no-tool',kind:'CHAT',tools:true,streaming:false,maxTokens:256};
  await request('/admin/models/'+agent,{expectedRevision:0,enabled:true,config},owner,'PUT');
  const spec={name:'值班查单',mode:'AGENT',description:'合成工单只读',instructions:'Use MCP09',modelRef:agent+'@1',
    historyTurns:0,topK:3,timeoutSeconds:20,tools:['lookup_ticket'],requiredTools:['lookup_ticket'],inputNames:['workOrderId']};
  const policy={expectedRevision:0,ttlSeconds:900,rules:[{tool:'lookup_ticket',mode:'SINGLE'}]};
  await request('/admin/agents/'+agent+'/configured-draft',{expectedRevision:0,spec,policy},owner,'PUT');
  await request('/admin/agents/'+agent+'/publish',{revision:1,expectedDeploymentVersion:0},owner);
  const role='on-duty';
  await save('role',{project,key:role,name:'专线复核',baseRole:'REVIEWER',maxInFlight:1,
    rights:{agents:[agent],documents:[],objects:['lookup_ticket/WO-21']}});
  for(const [user,displayName] of [[first,'白班复核'],[second,'夜班复核']]){
    const temp=password(),username=user.username;
    await save('account',{username,displayName,password:temp,enabled:true,superAdmin:false});
    await save('grant',{project,username,role,enabled:true});
    const change=(await request('/identity/login',{username,password:temp})).token;
    await request('/identity/password',{currentPassword:temp,password:user.password},change);
  }
  await request('/identity/logout',{},session);
}
const button=(where,name)=>where.getByRole('button',{name,exact:true});
const desk=p=>p.locator('#opsDesk[open]');
const pageKey=(p,id)=>p.locator('#opsDesk [data-ops="'+id+'"]');
async function tab(p,id){
  await pageKey(p,id).click();
  await p.locator('#opsDesk [data-ops="'+id+'"][aria-pressed=true]').waitFor();
}
async function open(p,id){
  await p.click('#opsOpen');
  await tab(p,id);
}
async function close(p){await button(desk(p),'关闭').click();}
async function fits(p){
  for(const width of [1440,940,390,320]){
    await p.setViewportSize({width,height:900});
    assert.ok(await p.evaluate(()=>{
      const d=document.querySelector('dialog[open]');
      return document.documentElement.scrollWidth<=innerWidth+1&&(!d||d.scrollWidth<=d.clientWidth+1);
    }),'overflow '+width);
  }
  await p.setViewportSize({width:1440,height:940});
}
async function enter(browser,user){
  const context=await browser.newContext({viewport:{width:1440,height:940},serviceWorkers:'block'});
  context.setDefaultTimeout(9000);
  context.on('page',p=>{
    p.on('dialog',d=>d.accept());
    p.on('pageerror',err=>problems.push(err.name));
    p.on('response',r=>{if(r.status()>=400&&r.status()!==409)problems.push(new URL(r.url()).pathname+' '+r.status());});
  });
  await context.route('**/*',r=>r.request().url().startsWith(base+'/')?r.continue():r.abort());
  const portal=await context.newPage();
  await portal.goto(base);
  await portal.fill('#idSignIn [name=username]',user.username);
  await portal.fill('#idSignIn [name=password]',user.password);
  await portal.click('#idSignIn button.primary');
  const opened=portal.waitForEvent('popup');
  await portal.click('[data-project="line-a"]');
  const work=await opened;
  await work.waitForSelector('#opsOpen');
  return {portal,work};
}

async function configure(owner){
  await open(owner,'policy');
  const form=desk(owner);
  await form.locator('[name=enabled]').check();
  await form.locator('[name=primary]').selectOption(first.username);
  await form.locator('[name=backup]').selectOption(first.username);
  await button(form,'保存通知策略').click();
  await form.locator('.ops-alert').filter({hasText:'不同成员'}).waitFor();
  await form.locator('[name=backup]').selectOption(second.username);
  await fits(owner);
  await button(form,'保存通知策略').click();
  await form.locator('.ops-status').filter({hasText:'已保存'}).waitFor();
  await tab(owner,'delivery');
  await form.getByText('外部消息投递').waitFor();
  await close(owner);
  console.log('PASS owner policy guard, setup and delivery overview');
}

async function transfer(day,night){
  await open(day,'duty');
  assert.equal(await pageKey(day,'policy').count(),0);
  await desk(day).locator('[name=target]').selectOption(second.username);
  await desk(day).locator('[name=reason]').fill('白班交接 · 合成工单组');
  await button(desk(day),'申请交班').click();
  await button(desk(day),'撤回交班').waitFor();
  await close(day);
  await open(night,'messages');
  const event=desk(night).locator('.ops-message').filter({hasText:'有人申请交班'}).first();
  await event.waitFor();
  await fits(night);
  await button(event,'标为已读').click();
  await desk(night).locator('.ops-status').filter({hasText:'已标记'}).waitFor();
  await button(event,'查看交接').click();
  await desk(night).locator('[name=reason]').fill('夜班已核对项目范围');
  await button(desk(night),'确认接班').click();
  await desk(night).locator('.ops-person').filter({hasText:'当班主值'}).filter({hasText:second.username}).waitFor();
  await close(night);
  console.log('PASS distinct duty accounts, handover notification, read, accept and updated shift');
}

async function review(p,q){
  const card=p.locator('#cards .card').filter({hasText:agent});
  await button(card,'开始对话').click();
  await p.fill('#fields input','WO-21');
  await p.fill('#message','MCP09');
  await p.click('#send');
  await button(p,'查看进度与催办').click();
  const item=desk(p).locator('.ops-item').filter({hasText:agent});
  await button(item,'催办').click();
  await item.filter({hasText:'已催办 1 次'}).waitFor();
  assert.equal(await button(item,'催办').count(),0);
  await button(item,'回到原申请').click();
  assert.equal(await p.inputValue('#fields input'),'WO-21');
  assert.equal(await p.inputValue('#message'),'MCP09');
  await open(q,'messages');
  await desk(q).locator('.ops-message').filter({hasText:'收到催办'}).first().waitFor();
  await button(desk(q),'全部已读').click();
  await desk(q).getByText('未读 0 条',{exact:true}).waitFor();
  await tab(q,'tasks');
  await desk(q).getByLabel('搜索审批事项').fill(agent);
  await fits(q);
  await button(desk(q).locator('.ops-item').filter({hasText:agent}),'去审批').click();
  const ticket=q.locator('.approvalItem').filter({hasText:agent});
  await ticket.locator('textarea').fill('合成验收仅允许查看 WO-21');
  await button(ticket,'同意调用').click();
  await ticket.waitFor({state:'hidden'});
  await button(p,'刷新审批状态').click();
  await button(p,'执行已批准的请求').waitFor();
  console.log('PASS reminder cooldown, message, source review and preserved original input, no execution');
}

async function offboard(portal,user){
  await portal.click('#idPortal [data-page=accounts]');
  const person=portal.locator('#idPortal tbody tr').filter({hasText:user.username});
  await button(person,'离职回收').click();
  const dialog=portal.locator('#idPortal dialog[open]');
  await dialog.locator('.ops-affected').filter({hasText:'值班与交接'}).waitFor();
  await fits(portal);
  await dialog.locator('[name=reason]').fill('合成调岗 001 · 离职确认');
  await dialog.locator('[name=confirm]').fill('other');
  await button(dialog,'确认离职回收').click();
  await dialog.locator('.id-error').filter({hasText:'不一致'}).waitFor();
  await dialog.locator('[name=confirm]').fill(user.username);
  await button(dialog,'确认离职回收').click();
  await dialog.waitFor({state:'hidden'});
  await person.getByText('已离职',{exact:true}).waitFor();
  assert.equal(await person.locator('button').count(),0);
  console.log('PASS offboarding impact, typed confirmation, revoked account has no edit/enable actions');
}

(async()=>{
  await seed();
  const browser=await chromium.launch({headless:true,executablePath:chrome});
  try{
    stage='owner login';
    const {work:p,portal}=await enter(browser,root);
    stage='policy';
    await configure(p);
    stage='two separate reviewer workspaces';
    const {work:day}=await enter(browser,first);
    const {work:night}=await enter(browser,second);
    stage='handover';
    await transfer(day,night);
    stage='submit and remind';
    await review(p,night);
    stage='duty audit';
    await open(p,'duty');
    await p.click('#opsDesk summary');
    await desk(p).locator('.ops-log').filter({hasText:'确认接班'}).first().waitFor();
    await close(p);
    stage='offboarding';
    await offboard(portal,second);
    assert.deepEqual(problems,[]);
    console.log('PASS desktop/mobile 1440/940/390/320 with isolated local Chrome');
  }finally{await browser.close();}
})().catch(err=>{
  // Playwright logs can contain form data. Emit only the failing step, line and status codes.
  const line=err.stack?.match(/operations_ui\.cjs:(\d+)/)?.[1]||'?';
  console.log('FAIL',stage,line,err.name,err.message?.startsWith('HTTP ')?err.message:'',problems.slice(0,6));
  process.exitCode=1;
});
