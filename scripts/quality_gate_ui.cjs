'use strict';
// Disposable local fixture. Verify the editor and gate share a single release workflow.
const assert = require('node:assert/strict');
const {randomUUID} = require('node:crypto');
const {chromium} = require('playwright');
const {CW_TEST_URL:base,CW_ADMIN_TOKEN:admin,CW_SOAK:soak} = process.env;
delete process.env.CW_ADMIN_TOKEN;
const tag=randomUUID().slice(0,8), key='guard-'+tag, model='lab-'+tag;
const path='/admin/agents/'+key;

async function api(uri,method='GET',body) {
  const r=await fetch(base+uri,{method,redirect:'error',body:JSON.stringify(body),
    headers:{Authorization:'Bearer '+admin,'Content-Type':'application/json'}});
  assert.ok(r.ok,method+' '+uri+' '+r.status);
  return r.json();
}

async function seed() {
  await api('/admin/models/'+model,'PUT',{expectedRevision:0,enabled:true,config:{
    name:'回归模型',provider:'lab',model:'ok',kind:'CHAT',maxTokens:256,streaming:false,tools:false
  }});
  await api(path,'PUT',{expectedRevision:0,spec:{
    name:'合成质检 '+tag,description:'synthetic',mode:'CHAT',modelRef:model+'@1',historyTurns:0,
    instructions:'Synthetic acceptance',topK:3,timeoutSeconds:15
  }});
  return api('/admin/evaluations/suites','POST',{key:'suite-'+tag,name:'合成发布验收',expectedRevision:0,
    questions:[{id:'code',message:'Synthetic check',expected:['OK'],abstain:false}],
    policy:{minScore:.8,minCoverage:1,maxDrop:.05,maxP95Ms:10000,maxCostNano:5000000000,
      requiredMetrics:['execution','task','abstention']}});
}

async function verify(browser,suite) {
  const page=await browser.newPage({viewport:{width:1440,height:910},serviceWorkers:'block'});
  page.setDefaultTimeout(16000);
  const errors=[],publishes=[];
  page.on('pageerror',e=>errors.push(e.name));
  page.on('dialog',d=>d.accept());
  page.on('response',r=>{
    if(r.url()===base+path+'/publish')publishes.push(r.status());
  });
  await page.goto(base);
  await page.fill('#token',admin);
  await page.click('#login button');
  async function open() {
    await page.click('#nav [data-go=quality]');
    await page.selectOption('#qualityAgent',key);
    await page.click('#qualityGateTab');
  }
  const state=code=>page.waitForSelector('#qualityState[data-state='+code+']');
  await open();
  await state('OFF');
  await page.check('#qualityEnabled');
  await page.selectOption('#qualitySuite',suite.id);
  await page.fill('#qualityAge','30');
  await page.click('#qualitySave');
  await state('READY');
  await page.click('#qualityEdit');
  await page.click('button[form=settings][value=publish]');
  await state('PASSED');
  assert.deepEqual(publishes,[409]);
  const result=await api(path+'/regression');
  assert.equal(result.draftRevision,2);
  assert.equal(result.deploymentVersion,0);
  assert.equal(result.maxAgeMinutes,30);
  assert.ok(!(await api(path)).activeId);
  for(const width of [1440,390,320]) {
    await page.setViewportSize({width,height:880});
    assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'Overflow '+width);
  }
  await page.setViewportSize({width:1440,height:880});
  const report=page.waitForResponse(r=>r.url()===base+'/admin/evaluations/jobs/'+result.jobId&&r.ok());
  await page.click('#qualityReport');
  await report;
  await page.waitForSelector('#evMeta:not(:empty)');
  await open();
  await state('PASSED');
  await page.click('#qualityPublish');
  await page.waitForSelector('#qaApiSample',{state:'attached'});
  assert.deepEqual(publishes,[409,200]);
  assert.equal((await api(path)).deploymentVersion,1);
  assert.deepEqual(errors,[]);
}

(async()=>{
  assert.ok(soak==='isolated' && admin && /^http:\/\/127\.0\.0\.1:[1-9]\d{0,4}$/.test(base)
    && new URL(base).origin===base,'Requires isolated loopback CW_TEST_URL, CW_SOAK=isolated and CW_ADMIN_TOKEN');
  const suite=await seed();
  const browser=await chromium.launch({headless:true,executablePath:process.env.CW_CHROME});
  try {await verify(browser,suite);}
  finally {await browser.close();}
  console.log('PASS bind, editor 409, PASS v2 without traffic, widths 1440/390/320, pinned report, confirm and open API');
})().catch(error=>{
  const message=error.message.split('\n')[0].replaceAll(admin||'','').slice(0,160);
  console.error(error.name,error.stack?.match(/quality_gate_ui\.cjs:\d+/)?.[0],message);
  process.exitCode=1;
});
