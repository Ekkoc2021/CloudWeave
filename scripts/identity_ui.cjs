'use strict';
// Disposable, empty identity database only. Credentials remain in memory.
// Set CW_SOAK=isolated, CW_TEST_URL, CW_SETUP_TOKEN, CW_CHROME. Never run against a shared deployment.
const {chromium}=require('playwright');
const assert=require('node:assert/strict');
const {randomBytes}=require('node:crypto');
const {CW_SOAK:mode,CW_TEST_URL:base,CW_CHROME:chrome,CW_SETUP_TOKEN:bootstrap}=process.env;
const suffix=randomBytes(4).toString('hex');
const randomPassword=()=>randomBytes(24).toString('base64url');
const owner='admin-'+suffix,user='viewer-'+suffix,tenant='company-'+suffix,project='pilot-'+suffix;
const rootPassword=randomPassword(),temporary=randomPassword(),password=randomPassword();
let phase='preconditions';
const issues=[];

async function pageOf(browser){
  const context=await browser.newContext({viewport:{width:1440,height:960},serviceWorkers:'block'});
  context.setDefaultTimeout(8000);
  context.on('page',page=>{
    page.on('pageerror',e=>issues.push(e.name));
    page.on('dialog',d=>d.accept());
  });
  await context.route('**/*',route=>{
    if(route.request().url().startsWith(base+'/'))return route.continue();
    issues.push('unexpected origin');
    return route.abort();
  });
  const page=await context.newPage();
  await page.goto(base);
  return page;
}

async function fits(page){
  for(const width of [1440,920,390,320]){
    await page.setViewportSize({width,height:930});
    assert.ok(await page.evaluate(()=>{
      const dialog=document.querySelector('#idPortal dialog[open]');
      return document.documentElement.scrollWidth<=innerWidth+1&&
        (!dialog||dialog.scrollWidth<=dialog.clientWidth+1);
    }),'horizontal overflow at '+width);
  }
  await page.setViewportSize({width:1440,height:960});
}
async function fill(form,data){
  for(const [key,value] of Object.entries(data)){
    const control=form.locator('[name="'+key+'"]');
    if(typeof value==='boolean')await control.setChecked(value);
    else if(await control.evaluate(n=>n.tagName==='SELECT'))await control.selectOption(value);
    else await control.fill(value);
  }
}
async function signIn(page,name,secret){
  const form=page.locator('#idSignIn');
  await fill(form,{username:name,password:secret});
  await form.locator('button.primary').click();
  await page.waitForSelector('#idPortal');
}
const tab=(page,id)=>page.click('#idPortal [data-page="'+id+'"]');
const button=(where,name)=>where.getByRole('button',{name,exact:true});
const dialog=page=>page.locator('#idPortal dialog[open]');
async function save(page,data={}){
  const form=dialog(page);
  await fill(form,data);
  await form.locator('button.primary').click();
  await form.waitFor({state:'hidden'});
}
async function team(browser){
  const p=await pageOf(browser);
  phase='initial setup';
  await p.waitForSelector('[name=setupToken]');
  assert.ok(await p.isVisible('#login button')&&await p.isVisible('#token'));
  await fits(p);
  const setup=p.locator('.id-auth-form');
  await fill(setup,{setupToken:bootstrap,username:owner,displayName:'平台管理员',password:rootPassword,confirm:rootPassword});
  await setup.locator('button.primary').click();
  await signIn(p,owner,rootPassword);
  await p.waitForSelector('[data-page=accounts]');
  await fits(p);
  console.log('PASS guarded setup, owner login, visible legacy form, 1440/920/390/320');
  phase='tenant, project, department';
  await tab(p,'tenants');
  await button(p,'新建租户').click();
  await save(p,{key:tenant,name:'合成专线生产线'});
  await button(p,'新建项目').click();
  await save(p,{key:project,name:'工单演练',tenant});
  await fits(p);
  await tab(p,'departments');
  await button(p,'新建部门').click();
  await save(p,{key:tenant,name:'网络运维'});
  phase='create account';
  await tab(p,'accounts');
  await button(p,'新增成员').click();
  await fits(p);
  await save(p,{username:user,displayName:'模拟坐席',department:tenant,password:temporary,confirm:temporary});
  await fits(p);
  phase='role and grant';
  await tab(p,'roles');
  await button(p,'新建自定义角色').click();
  await save(p,{project,key:'observer',name:'接线员',baseRole:'VIEWER',maxInFlight:'2'});
  await button(p,'分配项目角色').click();
  await save(p,{username:user,project,role:'observer'});
  await fits(p);
  console.log('PASS tenant, project, department, member, custom role and scoped grant');
  phase='owner workspace';
  await tab(p,'projects');
  const popup=p.waitForEvent('popup');
  await p.click('[data-project="'+project+'"]');
  const work=await popup;
  await work.waitForSelector('#home');
  await work.waitForSelector('.id-return');
  assert.ok(await work.isVisible('#guideNew'));
  assert.ok((await work.innerText('#project')).includes(project));
  assert.equal(work.url(),base+'/');
  await work.close();
  phase='forced rotation';
  const v=await pageOf(browser);
  await signIn(v,user,temporary);
  assert.equal(await v.locator('[data-page=projects]').count(),0);
  await button(v,'设置新密码').click();
  await save(v,{currentPassword:temporary,password,confirm:password});
  await signIn(v,user,password);
  await v.waitForSelector('[data-project="'+project+'"]');
  assert.equal(await v.locator('[data-project]').count(),1);
  assert.equal(await v.locator('[data-page=accounts]').count(),0);
  phase='viewer workspace';
  const opened=v.waitForEvent('popup');
  await v.click('[data-project="'+project+'"]');
  const viewer=await opened;
  await viewer.waitForSelector('#home');
  await viewer.waitForSelector('.id-return');
  assert.ok(!await viewer.isVisible('#guideNew'));
  await viewer.close();
  console.log('PASS two scoped workspaces, forced password change, no credential in project URL');
  phase='audit and sessions';
  await tab(p,'audit');
  await fits(p);
  await tab(p,'personal');
  await fits(p);
  await tab(p,'accounts');
  phase='stale account revision';
  const row=p.locator('#idPortal tbody tr').filter({hasText:user});
  await button(row,'停用').click();
  const stale=p.waitForResponse(r=>r.url()===base+'/identity/admin/account'&&r.request().method()==='POST');
  await dialog(p).locator('button.primary').click();
  assert.equal((await stale).status(),409);
  await p.click('#idConflictRefresh');
  await row.waitFor();
  phase='disable after reloading';
  await button(row,'停用').click();
  await save(p);
  phase='disabled session';
  await button(v,'刷新').click();
  await v.waitForSelector('#idSignIn');
  phase='enable account';
  await button(row,'启用').click();
  await save(p);
  phase='reset password';
  await button(row,'重置密码').click();
  await save(p,{password:temporary,confirm:temporary});
  phase='sign out';
  await button(p,'退出登录').click();
  await p.waitForSelector('#idSignIn');
  assert.deepEqual(issues,[]);
  console.log('PASS stale revision refused, refreshed, disabled session revoked, re-enable, password reset, audit, sign-out');
}
(async()=>{
  assert.ok(mode==='isolated'&&bootstrap&&base==='http://127.0.0.1:18357');
  const status=await (await fetch(base+'/identity/status',{redirect:'error'})).json();
  assert.ok(status.setupEnabled&&!status.initialized&&!status.mfaRequired);
  const browser=await chromium.launch({headless:true,executablePath:chrome});
  try{await team(browser);}finally{await browser.close();}
})().catch(e=>{
  console.error('FAIL identity UI',phase,e.name,e.stack?.match(/identity_ui\.cjs:\d+/)?.[0]);
  process.exitCode=1;
});
