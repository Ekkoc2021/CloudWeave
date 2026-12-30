'use strict';
// Disposable loopback application with test-resilience.json only. No live ticket, model or MCP calls.
const assert = require('node:assert/strict');
const {randomUUID} = require('node:crypto');
const {chromium} = require('playwright');
const {CW_TEST_URL:base, CW_ADMIN_TOKEN:admin, CW_SOAK:soak} = process.env;
delete process.env.CW_ADMIN_TOKEN;
const tag = randomUUID().slice(0,8);
const agent = 'qa-ui-'+tag, model = 'qa-model-'+tag, subject = 'qa-reader-'+tag;
const draft = '/admin/agents/'+agent, member = '/admin/access/members/'+subject;
const tool = 'lookup_ticket';

async function api(path, method='GET', body) {
  const response = await fetch(base+path, {
    method, redirect:'error', body:JSON.stringify(body),
    headers:{Authorization:'Bearer '+admin, 'Content-Type':'application/json'}
  });
  assert.ok(response.ok, method+' '+path+' HTTP '+response.status);
  if (method==='GET') return response.json();
  // Discard all write responses, including the synthetic member's ephemeral credential.
  await response.body?.cancel();
}

async function prepare() {
  await api('/admin/models/'+model,'PUT',{expectedRevision:0,enabled:true,config:{
    name:'合成权限预演',provider:'lab',model:'no-tool',kind:'CHAT',tools:true,streaming:false,maxTokens:256
  }});
  const spec = {
    name:'权限预演 '+tag,description:'synthetic',mode:'AGENT',instructions:'Synthetic fixture only',
    modelRef:model+'@1',historyTurns:0,timeoutSeconds:30,topK:3,
    inputNames:['workOrderId'],tools:[tool],requiredTools:[tool]
  };
  await api(draft,'PUT',{expectedRevision:0,spec});
  await api(draft+'/publish','POST',{revision:1,expectedDeploymentVersion:0});
  await api(draft,'PUT',{expectedRevision:1,spec:{...spec,description:'synthetic v2'}});
  await api(member,'PUT',{expectedVersion:0,profile:{
    role:'VIEWER',channel:'KEY',enabled:true,delegable:false,maxInFlight:1,
    rights:{agents:[agent],documents:[],objects:[tool+'/WO-21']}
  }});
}

async function check(browser) {
  const page = await browser.newPage({viewport:{width:1440,height:910},serviceWorkers:'block'});
  page.setDefaultTimeout(15000);
  let previews = 0;
  const errors = [];
  page.on('pageerror',e=>errors.push(e.name));
  // No UI writes permitted, even if a regression accidentally connects preview to a run endpoint.
  await page.route('**/*', route=>{
    const req = route.request(), url = new URL(req.url());
    if (url.origin===base && req.method()==='GET') return route.continue();
    if (url.origin===base && req.method()==='POST' && url.pathname===draft+'/access-preview') {
      previews++;
      return route.continue();
    }
    errors.push('Unexpected '+req.method()+' '+url.pathname);
    return route.abort();
  });
  // Run serially in a disposable project. Compare isolated project counters as well as UI requests.
  const counters = async () => {
    const {runs,usage} = await api('/admin/governance/overview?minutes=60');
    assert.ok(Number.isInteger(runs.runs) && Number.isInteger(usage.calls));
    return [runs.runs,usage.calls];
  };
  const before = await counters();
  await page.goto(base);
  await page.fill('#token',admin);
  await page.click('#login button');
  await page.click('#nav [data-go=quality]');
  await page.selectOption('#qualityAgent',agent);
  await page.locator('#qualityRevision').filter({hasText:'v2 · AGENT'}).waitFor();
  await page.waitForSelector('#qaSubject:enabled');
  await page.selectOption('#qaSubject',subject);
  await page.fill('#qaAccessMessage','QA_SYNTHETIC_PERMISSION');
  const input = page.locator('#qaAccessField0[data-input=workOrderId]');
  const result = page.locator('#qaAccessResult');
  async function preview(order, verdict) {
    await input.fill(order);
    assert.equal((await result.textContent()).trim(),'','Stale decision after input change');
    await page.getByRole('button',{name:'开始预演',exact:true}).click();
    await result.locator('h3[data-verdict='+verdict+']').waitFor();
    const summary = await result.innerText();
    assert.match(summary,/草稿 v2 · 成员 v2/);
    assert.ok(!summary.includes(order) && !summary.includes('QA_SYNTHETIC_PERMISSION'));
    for (const width of [1440,390,320]) {
      await page.setViewportSize({width,height:880});
      const overflow = await page.evaluate(()=>document.documentElement.scrollWidth-innerWidth);
      assert.ok(overflow<=1,verdict+' overflow '+overflow+'px at '+width);
    }
  }
  await preview('WO-21','ALLOW');
  await preview('WO-22','DENY');
  await result.locator('[data-code=OBJECT_DENIED]').waitFor();
  await api(draft+'/tool-policy','PUT',{expectedRevision:0,ttlSeconds:300,rules:[{tool,mode:'SINGLE'}]});
  await preview('WO-21','REVIEW');
  assert.match(await result.innerText(),/审批人数 1/);
  await page.click('#qualityApiTab');
  await page.locator('#qualityContent .qaApi').waitFor();
  assert.equal(await result.count(),0);
  await page.click('#qualityAccessTab');
  await page.waitForSelector('#qaSubject:enabled');
  assert.equal(await page.inputValue('#qaSubject'),'');
  assert.equal(await input.inputValue(),'');
  assert.equal((await result.textContent()).trim(),'');
  assert.equal(previews,3);
  assert.deepEqual(errors,[]);
  assert.deepEqual(await counters(),before,'Unexpected run or billable call');
  const approvals = await api('/admin/tool-approvals');
  assert.ok(!approvals.some(row=>row.agentKey===agent),'Unexpected approval');
}

(async()=>{
  assert.ok(soak==='isolated' && admin && /^http:\/\/127\.0\.0\.1:[1-9]\d{0,4}$/.test(base)
    && new URL(base).origin===base,'Requires isolated loopback CW_TEST_URL, CW_SOAK=isolated and CW_ADMIN_TOKEN');
  await prepare();
  await api(member+'/rotate','POST',{expectedVersion:1,days:1});
  try {
    const browser = await chromium.launch({headless:true,executablePath:process.env.CW_CHROME});
    try { await check(browser); }
    finally { await browser.close(); }
  } finally {
    await api(member+'/revoke','POST',{expectedVersion:2});
  }
  console.log('PASS saved draft v2, ALLOW/DENY/REVIEW, 1440/390/320px, cleared tab, zero runs and approvals');
})().catch(error=>{
  const message = error.message.split('\n')[0].replaceAll(admin||'','').slice(0,160);
  console.error(error.name,error.stack?.match(/quality_access_ui\.cjs:\d+/)?.[0],message);
  process.exitCode = 1;
});
