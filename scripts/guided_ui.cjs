'use strict';
// A disposable project with test-resilience.json and the loopback model_fixture only.
// No publishing or chat calls. Only the synthetic manual imports via lab-vector.
const assert=require('node:assert/strict');
const {randomUUID}=require('node:crypto');
const {chromium}=require('playwright');
const {CW_TEST_URL:base,CW_ADMIN_TOKEN:admin,CW_USER_TOKEN:viewer,CW_SOAK:soak}=process.env;
delete process.env.CW_ADMIN_TOKEN;
delete process.env.CW_USER_TOKEN;
const tag=randomUUID().slice(0,8), model='gd-'+tag, vector='gd-v-'+tag, kb='gd-kb-'+tag;
const agent='gd-agent-'+tag, expert='gd-expert-'+tag;
const drafts='/admin/agents/';

async function api(path,method='GET',body){
  const res=await fetch(base+path,{method,redirect:'error',body:JSON.stringify(body),
    headers:{Authorization:'Bearer '+admin,'Content-Type':'application/json'}});
  assert.ok(res.ok,method+' '+path+' '+res.status);
  return res.json();
}

async function seed(){
  await api('/admin/models/'+model,'PUT',{expectedRevision:0,enabled:true,config:{
    name:'分步演示模型',kind:'CHAT',provider:'lab',model:'no-tool',streaming:false,tools:true,maxTokens:256
  }});
  await api('/admin/models/'+vector,'PUT',{expectedRevision:0,enabled:true,config:{
    name:'分步演示向量',kind:'EMBEDDING',provider:'lab-vector',model:'index-only',streaming:false,tools:false
  }});
  await api('/admin/knowledge-bases/'+kb+'/documents/example','PUT',{
    title:'合成演练',embeddingRef:vector+'@1',text:'合成演练。专线故障先记录影响范围和起始时间，再转交值班人员。'
  });
}

async function verify(browser){
  const errors=[], writes=[];
  const page=await browser.newPage({viewport:{width:1440,height:910},serviceWorkers:'block'});
  page.setDefaultTimeout(14000);
  page.on('pageerror',e=>errors.push(e.name));
  // Fail closed if a UI change tries to run, probe or publish from the wizard.
  await page.route('**/*',route=>{
    const req=route.request(), url=new URL(req.url());
    if(url.origin===base){
      if(req.method()==='GET')return route.continue();
      if(req.method()==='POST'&&/^\/admin\/agents\/[\w.-]+\/preflight$/.test(url.pathname))return route.continue();
      if(req.method()==='PUT'&&/^\/admin\/agents\/[\w.-]+(\/configured-draft)?$/.test(url.pathname)){
        writes.push(url.pathname);
        return route.continue();
      }
    }
    errors.push(req.method()+' '+url.pathname);
    return route.abort();
  });
  async function desktop(){
    await page.setViewportSize({width:1440,height:910});
  }
  async function widths(){
    for(const width of [1440,390,320]){
      await page.setViewportSize({width,height:820});
      assert.ok(await page.evaluate(()=>{
        const q=document.getElementById('guided'),scroll=q.querySelector('.gdScroll');
        return q.scrollWidth<=q.clientWidth+1&&scroll.scrollWidth<=scroll.clientWidth+1&&
          document.documentElement.scrollWidth<=innerWidth+1;
      }),'overflow '+width);
    }
    await desktop();
  }
  const next=()=>page.click('#gdNext');
  const login=async (p,t)=>{
    await p.goto(base);
    await p.fill('#token',t);
    await p.click('#login button');
    await p.waitForSelector('#home');
  };
  const tool=()=>page.locator('#guided input[value="lookup_ticket"]');
  const field=()=>page.locator('#guided input[data-field="workOrderId"]');
  await login(page,admin);

  // A missing credential must never result in an unreviewed save or a chat request.
  const providers='**/admin/models/providers';
  await page.route(providers,r=>r.fulfill({json:[]}));
  await page.click('#guideDemo');
  await page.waitForSelector('#gdIssue:not([hidden])');
  assert.equal(writes.length,0);
  await page.click('#gdClose');
  await page.unroute(providers);
  await page.click('#guideDemo');
  await page.waitForSelector('#edit:not([hidden]) #key[readonly]');
  const demo=await page.inputValue('#key');
  assert.ok(demo.startsWith('line-demo-'));
  const saved=await api(drafts+demo);
  assert.ok(saved.revision===1&&!saved.activeId&&saved.spec.mode==='CHAT');
  assert.match(await page.inputValue('#testMessage'),/合成演练/);
  assert.deepEqual(writes,[drafts+demo]);
  console.log('PASS missing provider blocked and one-click synthetic demo saved without publication');

  await page.click('#nav [data-go=home]');
  const prompt='你是专线合成测试助手。按授权和文档回答。';
  await page.fill('#quickPrompt',prompt);
  await page.click('#guideNew');
  await page.click('#gdModeCOMPOSED');
  assert.equal(await page.inputValue('#gdPrompt'),prompt);
  await widths();
  await page.fill('#gdKey',demo);
  await next();
  await page.locator('#gdIssue').filter({hasText:'标识已存在'}).waitFor();
  assert.equal(writes.length,1);
  await page.fill('#gdKey',agent);
  await next();
  await tool().check();
  await page.selectOption('#gdModel',model+'@1');
  await page.selectOption('#gdKb',kb);
  await page.selectOption('#gdApproval','DUAL');
  assert.ok(await field().evaluate(node=>node.required));
  await field().fill('WO-21');
  await widths();
  await next();
  await page.waitForSelector('#gdExpert');
  assert.equal(writes.length,1);
  await widths();
  await page.click('#gdBack');
  assert.equal(await field().inputValue(),'WO-21');
  assert.equal(await page.inputValue('#gdKb'),kb);
  await next();
  await page.waitForSelector('#gdExpert');
  await next();
  await page.waitForFunction(k=>!document.querySelector('#edit').hidden&&document.querySelector('#key').value===k,agent);
  const draft=await api(drafts+agent),policy=await api(drafts+agent+'/tool-policy');
  assert.ok(draft.revision===1&&!draft.activeId);
  assert.deepEqual(draft.spec.inputNames,['workOrderId']);
  assert.deepEqual(draft.spec.requiredTools,['lookup_ticket']);
  assert.equal(draft.spec.modelRef,model+'@1');
  assert.equal(draft.spec.knowledgeBase,kb);
  assert.equal(draft.spec.apiOutput.reasoning,'OFF');
  assert.equal(policy.rules[0].mode,'DUAL');
  assert.deepEqual(writes,[drafts+demo,drafts+agent+'/configured-draft']);
  console.log('PASS key collision, back navigation, resource binding, required input, atomic DUAL policy, 1440/390/320');

  await page.click('#nav [data-go=home]');
  await page.click('#guideNew');
  await page.click('#gdModeAGENT');
  await page.fill('#gdKey',expert);
  await next();
  await page.click('#gdFixTools');
  await page.waitForSelector('#capabilities:not([hidden])');
  await page.click('#gdResume');
  await tool().check();
  await page.selectOption('#gdModel',model+'@1');
  await field().fill('WO-23');
  await next();
  await page.click('#gdExpert');
  await page.waitForFunction(k=>document.querySelector('#key').value===k,expert);
  assert.equal(await page.inputValue('#modelRef'),model+'@1');
  assert.equal(await page.inputValue('#inputNames'),'workOrderId');
  assert.equal(await page.inputValue('#ruleList select'),'SINGLE');
  assert.equal(await page.inputValue('#deliveryReasoning'),'OFF');
  assert.equal(await page.locator('#tools .toolRequired:checked').count(),1);
  assert.equal(writes.length,2);
  const member=await browser.newPage();
  await login(member,viewer);
  for(const id of ['guideNew','guideDemo'])assert.ok(await member.locator('#'+id).isHidden());
  assert.deepEqual(errors,[]);
  console.log('PASS resource repair return, expert handoff without writes, restricted member view, no model or tool execution');
}

(async()=>{
  assert.ok(soak==='isolated'&&admin&&viewer&&/^http:\/\/127\.0\.0\.1:[1-9]\d{0,4}$/.test(base)
    && new URL(base).origin===base,'Requires disposable isolated CW_TEST_URL and two roles');
  await seed();
  const browser=await chromium.launch({headless:true,executablePath:process.env.CW_CHROME});
  try{await verify(browser);}finally{await browser.close();}
})().catch(error=>{
  const message=error.message.split('\n')[0].replaceAll(admin||'','').replaceAll(viewer||'','').slice(0,180);
  console.error(error.name,error.stack?.match(/guided_ui\.cjs:\d+/)?.[0],message);
  process.exitCode=1;
});
