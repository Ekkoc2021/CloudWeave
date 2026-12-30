'use strict';
// A new synthetic project only. Paid mode makes one short dialogue using the configured default.
// The browser does not export chat, trace, approval, credential or thinking data.
const assert=require('node:assert/strict');
const {randomUUID}=require('node:crypto');
const {chromium}=require('playwright');
const {CW_TEST_URL:base,CW_SOAK:soak,CW_ADMIN_TOKEN:owner,CW_USER_TOKEN:viewer,CW_CHROME:chrome}=process.env;
const real=process.argv.includes('--allow-paid-synthetic');
const tag=randomUUID().slice(0,8);
const member='/admin/access/members/dev-'+tag;
const model='starter-'+tag;
const errors=[];
let phase='startup';

async function api(path,method='GET',body,caller=owner){
  const r=await fetch(base+path,{method,redirect:'error',headers:{Authorization:'Bearer '+caller,
    'Content-Type':'application/json'},body:JSON.stringify(body)});
  assert.ok(r.ok,path+' HTTP '+r.status);
  return r.status===204?null:r.json();
}
async function login(browser,token){
  const page=await browser.newPage({viewport:{width:1440,height:980},serviceWorkers:'block'});
  page.on('pageerror',e=>errors.push(e.name));
  page.on('dialog',d=>d.accept());
  page.setDefaultTimeout(15000);
  await page.goto(base);
  await page.waitForSelector('#entry a.entryLearn');
  await page.fill('#token',token);
  await page.click('#login button');
  await page.waitForSelector('#home');
  return page;
}
async function fit(page){
  for(const width of [1440,940,390,320]){
    await page.setViewportSize({width,height:910});
    assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'overflow at '+width);
  }
  await page.setViewportSize({width:1440,height:980});
}
async function run(browser){
  if(!real)await api('/admin/models/'+model,'PUT',{expectedRevision:0,enabled:true,config:{
    name:'合成演示',provider:'lab',model:'ok',kind:'CHAT',maxTokens:256,tools:false,streaming:false}});
  phase='owner';
  const page=await login(browser,owner);
  const view=name=>page.click('[data-perspective="'+name+'"]');
  await fit(page);
  assert.ok(await page.isVisible('#guideNew'));
  await view('use');
  assert.ok(!await page.isVisible('#guideNew')&&!await page.isVisible('#nav [data-go=edit]'));
  await view('build');
  assert.ok(await page.isVisible('#deskActions')&&!await page.isVisible('#nav [data-go=production]'));
  await view('manage');
  phase='demo draft';
  let calls=0;
  page.on('request',req=>{
    if(req.method()==='POST'&&req.url().endsWith('/runs'))calls++;
  });
  const started=Date.now();
  await page.click('#guideDemo');
  await page.waitForSelector('#edit:not([hidden]) #key[readonly]');
  const ms=Date.now()-started;
  const key=await page.inputValue('#key');
  assert.match(key,/^line-demo-[\da-f]+$/);
  const draft=await api('/admin/agents/'+key);
  assert.ok(!draft.activeId&&draft.revision===1&&draft.spec.mode==='CHAT');
  assert.equal(draft.spec.apiOutput.reasoning,'OFF');
  if(real)assert.ok(!draft.spec.modelRef,'Use a new database with the default deployment only');
  else assert.equal(draft.spec.modelRef,model+'@1');
  assert.equal(calls,0);
  console.log('PASS perspectives and one-click draft ms',ms);
  phase='modes';
  const timeout=await page.inputValue('#timeoutSeconds');
  await page.click('#basicView');
  assert.ok(!await page.isVisible('#deliveryPanel'));
  await page.click('#fullView');
  assert.equal(await page.inputValue('#timeoutSeconds'),timeout);
  await page.fill('#instructions',draft.spec.instructions+' 合成回退测试');
  await page.click('#nav [data-go=home]');
  await page.click('#resumeEdit');
  assert.match(await page.inputValue('#instructions'),/合成回退测试$/);
  await page.fill('#instructions',draft.spec.instructions);
  await page.selectOption('#mode','RAG');
  await page.fill('#knowledgeBase','INVALID!');
  await page.click('#studioPreview');
  await page.locator('#fixDraft button').filter({hasText:'知识库'}).click();
  assert.equal(await page.evaluate(()=>document.activeElement.id),'knowledgeBase');
  await page.selectOption('#mode','CHAT');
  await page.click('#studioPreview');
  await page.locator('#studioStatus').filter({hasText:'预检通过'}).waitFor();
  assert.ok(!await page.isVisible('#fixDraft'));
  assert.equal(calls,0);
  phase='publish';
  await page.click('button[form=settings][value=publish]');
  await page.waitForSelector('#home');
  const card=page.locator('#cards .card').filter({hasText:key});
  await card.getByRole('button',{name:'开始对话'}).click();
  await page.fill('#message','合成演练。西区测试专线从 09:20 起中断，备用线路正常。只给出两个还需核实的报障信息，限 60 字。');
  phase='chat';
  const chatStart=Date.now();
  await page.click('#send');
  await page.locator('#progress').filter({hasText:'completed'}).waitFor({timeout:110000});
  const time=Date.now()-chatStart;
  const answer=(await page.locator('#thread .bubble:not(.mine)').last().innerText()).trim();
  assert.ok(answer.length>0);
  if(!real)assert.equal(answer,'OK [1]');
  assert.equal(calls,1);
  const id=(await page.innerText('#progress')).split(' · ')[1];
  assert.match(id,/^[a-f0-9-]{36}$/);
  phase='trace';
  await page.click('#reviewTrace');
  await page.waitForSelector('#lessonResults a[href$="#generation"]');
  await fit(page);
  const links=await page.locator('#lessonResults a').evaluateAll(all=>all.map(a=>a.getAttribute('href')));
  assert.ok(links.every(l=>/^\/learn\/trace-lab\.html#[a-z.]+$/.test(l)));
  const next=page.waitForEvent('popup');
  await page.click('#lessonResults a[href$="#generation"]');
  const lesson=await next;
  await lesson.waitForSelector('#route [aria-current=step][data-step=generation]');
  assert.equal(await lesson.evaluate(()=>document.referrer),'');
  await lesson.close();
  await page.fill('#lessonId','bad');
  assert.equal(await page.innerText('#lessonResults'),'');
  await page.click('#traceLookup button');
  assert.match(await page.innerText('#lessonResults'),/完整/);
  await page.click('#closeLesson');
  await page.waitForFunction(()=>document.querySelector('#lessonId').value==='');
  console.log('PASS preflight failure and recovery, publish, one run, trace to lesson, elapsed ms',time,'real',real);
  phase='scoped developer';
  await api(member,'PUT',{expectedVersion:0,profile:{role:'DEVELOPER',channel:'KEY',enabled:true,
    delegable:false,maxInFlight:1,rights:{agents:[key],documents:[],objects:[]}}});
  const dev=(await api(member+'/rotate','POST',{expectedVersion:1,days:1})).token;
  try{
    const developer=await login(browser,dev);
    assert.equal(await developer.locator('body').getAttribute('data-desk'),'build');
    assert.ok(!await developer.isVisible('#guideNew'));
    await developer.locator('#cards .card').filter({hasText:key}).getByRole('button',{name:'接口',exact:true}).click();
    await developer.waitForSelector('#integration[open]');
    assert.ok(!await developer.isVisible('#qualityFromContract'));
    assert.ok(!(await developer.innerText('#integrationExample')).includes(dev));
    await developer.keyboard.press('Escape');
    await developer.getByRole('button',{name:'修改草稿',exact:true}).click();
    await developer.waitForSelector('#devDraft');
    assert.ok(!await developer.isVisible('button[form=settings][value=publish]'));
    await developer.close();
  }finally{await api(member+'/revoke','POST',{expectedVersion:2});}
  phase='viewer';
  const user=await login(browser,viewer);
  assert.equal(await user.locator('body').getAttribute('data-desk'),'use');
  assert.ok(!await user.isVisible('#perspectives')&&!await user.isVisible('#quickForm'));
  await user.click('#lookupRun');
  await user.fill('#lessonId',id);
  await user.click('#traceLookup button');
  await user.locator('#lessonResults').filter({hasText:'不可见'}).waitFor();
  assert.equal(await user.locator('#lessonResults a').count(),0);
  assert.deepEqual(errors,[]);
  console.log('PASS scoped developer can inspect contract and edit only, viewer cannot read another actor trace');
}
(async()=>{
  assert.ok(soak==='isolated'&&owner&&viewer&&/^http:\/\/127\.0\.0\.1:[1-9]\d{0,4}$/.test(base));
  const browser=await chromium.launch({headless:true,executablePath:chrome});
  try{await run(browser);}finally{await browser.close();}
})().catch(e=>{
  console.error('FAIL',phase,e.name,e.stack?.match(/onboarding_check\.cjs:\d+/)?.[0]);
  process.exitCode=1;
});
