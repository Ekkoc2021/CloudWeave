'use strict';
// Disposable loopback only. Start the local64 backend and api_delivery_fixture.py.
// All created Agents use a synthetic tool-free model; the script cannot target a remote host.
const {chromium} = require('playwright');
const assert = require('node:assert/strict');
const {randomUUID} = require('node:crypto');
const base = (process.env.CW_SOAK === 'isolated' && process.env.CW_TEST_URL === 'http://127.0.0.1:58900'
    ? 'http://127.0.0.1:58900' : 'http://127.0.0.1:18164') + '';
const tag = randomUUID().slice(0, 8);
const admin = process.env.CW_ADMIN_TOKEN;
delete process.env.CW_ADMIN_TOKEN;

async function prepare() {
  assert.ok(admin);
  const model = 'qa-model-' + tag;
  const save = async (path, method, data) => {
    const response = await fetch(base + path, {
      method, redirect:'error', body:JSON.stringify(data),
      headers:{Authorization:'Bearer ' + admin, 'Content-Type':'application/json'}
    });
    assert.equal(response.status,200,path);
  };
  await save('/admin/models/'+model,'PUT',{expectedRevision:0,enabled:true,config:{
    name:'接口联调夹具',kind:'CHAT',model:'fixture64',provider:'local64',
    maxTokens:512,tools:true,streaming:true,thinking:true
  }});
  for (const [key, mode] of [['qa-stream-', 'AUTO'], ['qa-json-', 'JSON']]) {
    const path = '/admin/agents/' + key + tag;
    const apiOutput = mode === 'AUTO'
      ? {mode,reasoning:'STREAM',steps:'STREAM',answer:'STREAM'}
      : {mode,reasoning:'OFF',steps:'OFF',answer:'FINAL'};
    await save(path,'PUT',{expectedRevision:0,spec:{
      name:key+tag,description:'',instructions:'synthetic',mode:'CHAT',modelRef:model+'@1',
      historyTurns:0,timeoutSeconds:30,topK:3,tools:[],inputNames:[],apiOutput
    }});
    await save(path+'/publish','POST',{revision:1,expectedDeploymentVersion:0});
  }
}

async function check(browser) {
  const page = await browser.newPage({viewport:{width:1440,height:920}});
  page.setDefaultTimeout(15000);
  const errors = [], posts = [], reads = [];
  page.on('pageerror',e=>errors.push(e.name));
  page.on('request',request=>{
    const url = new URL(request.url());
    if (url.origin !== base) return;
    if (url.pathname.endsWith('/invoke') && request.method()==='POST') {
      posts.push({id:request.headers()['idempotency-key'],url:url.search,body:request.postData()});
    }
    if (url.pathname.endsWith('/events')) reads.push(request.headers()['last-event-id']);
  });
  const by = name => page.locator('#qaApi' + name);
  const fits = async width => {
    await page.setViewportSize({width,height:875});
    assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'overflow at '+width);
  };
  await page.goto(base);
  await page.fill('#token',admin);
  await page.click('#login button');
  await page.click('#nav [data-go=quality]');
  await page.selectOption('#qualityAgent','qa-stream-'+tag);
  await page.click('#qualityApiTab');
  await by('Sample').waitFor({state:'attached'});
  const example = await by('Sample').textContent();
  assert.ok(example.includes('/qa-stream-'+tag+'/invoke'));
  assert.ok(!example.includes(admin));
  await by('Message').fill('合成联调 A');
  assert.ok(await by('Send').isDisabled());
  await by('Consent').check();
  await by('Inputs').fill('{"notInContract":"blocked"}');
  await by('Send').click();
  await by('Status').filter({hasText:'请检查业务参数'}).waitFor();
  assert.equal(posts.length,0);
  await by('Inputs').fill('{}');
  await by('Mode').selectOption('SSE');
  await by('Send').click();
  await by('Status').filter({hasText:'已完成'}).waitFor();
  assert.equal(await by('Notes').textContent(),'token-Atoken-B');
  assert.ok(await by('Steps').locator('li').count()>=1);
  assert.equal(await by('Answer').textContent(),'查单完成');
  assert.match(await by('First').innerText(),/^\d+ ms$/);
  assert.match(await by('Elapsed').innerText(),/^\d+ ms$/);
  const last = Number(await by('Seq').innerText());
  assert.ok(last>1);
  await by('Probe').click();
  await by('Checks').filter({hasText:'续读通过'}).waitFor();
  assert.equal(Number(reads.at(-1)),last-1);
  assert.equal(posts.length,1);
  await by('Message').fill('编辑后的内容不得影响旧请求');
  await by('Replay').click();
  await by('Checks').filter({hasText:'幂等一致'}).waitFor();
  assert.equal(posts.length,2);
  assert.deepEqual(posts[0],posts[1]);
  assert.equal(posts[0].url,'?stream=true');
  assert.ok(posts[0].id);
  await fits(1440);
  await fits(390);
  await fits(1440);
  console.log('PASS explicit consent, invalid input blocked, actual SSE, cursor probe, immutable replay, 1440 / 390');

  // End the connection early while keeping the actual server-issued run ID.
  const cut = '**/v1/agents/qa-stream-'+tag+'/invoke?stream=true';
  await page.route(cut, async route=>{
    const res = await route.fetch();
    const frames = (await res.text()).split(/\r?\n\r?\n/).filter(block=>block.startsWith('id: '));
    assert.ok(frames.length>=3);
    await route.fulfill({status:200,contentType:'text/event-stream',
      headers:{'X-CW-Run-Id':res.headers()['x-cw-run-id']},body:frames[0]+'\n\n'});
  },{times:1});
  await by('Send').click();
  await page.waitForFunction(()=>document.getElementById('qaApiStatus').textContent==='已完成'
    &&document.getElementById('qaApiChecks').textContent==='');
  assert.equal(posts.length,3);
  assert.notEqual(posts[2].id,posts[1].id);
  assert.equal(reads.at(-1),'1');
  assert.equal(await by('Notes').textContent(),'token-Atoken-B');
  assert.equal(await by('Answer').textContent(),'查单完成');
  console.log('PASS dropped SSE response resumed from sequence 1 without a second POST');

  await by('Mode').selectOption('JSON');
  await by('Message').fill('合成联调 B');
  await by('Send').click();
  await page.waitForFunction(()=>document.getElementById('qaApiStatus').textContent==='已完成'
    &&document.getElementById('qaApiSeq').textContent==='—');
  assert.equal(posts[3].url,'?stream=false');
  assert.equal(await by('Notes').textContent(),'token-Atoken-B');
  assert.equal(await by('Answer').textContent(),'查单完成');
  assert.ok(await by('Probe').isDisabled());
  const read = page.waitForResponse(r=>r.url().endsWith('/result') && r.ok());
  await by('Result').click();
  await read;
  await page.selectOption('#qualityAgent','qa-json-'+tag);
  await page.click('#qualityApiTab');
  await by('Sample').filter({hasText:'qa-json-'+tag}).waitFor({state:'attached'});
  assert.equal(await by('Message').inputValue(),'');
  // Playwright's isDisabled() does not reflect the option element's own flag.
  assert.equal(await by('Mode').locator('option[value=SSE]').evaluate(option=>option.disabled),true);
  await by('Consent').check();
  await by('Message').fill('合成联调 C');
  await by('Send').click();
  await by('Status').filter({hasText:'已完成'}).waitFor();
  assert.equal(await by('Notes').textContent(),'');
  assert.equal(await by('Steps').textContent(),'');
  assert.equal(await by('Answer').textContent(),'查单完成');
  assert.equal(posts.length,5);
  await page.route('**/v1/agents/qa-json-'+tag+'/invoke',route=>route.fulfill({
    status:406,json:{code:'OUTPUT_MODE_NOT_ALLOWED',traceId:'synthetic-1234'}
  }),{times:1});
  await by('Send').click();
  await by('Status').filter({hasText:'HTTP 406'}).waitFor();
  assert.match(await by('Status').innerText(),/OUTPUT_MODE_NOT_ALLOWED/);
  assert.equal(await by('Answer').textContent(),'');
  assert.deepEqual(errors,[]);
  console.log('PASS JSON delivery, result GET, hidden channels, switched Agent, synthetic 406');
}

(async()=>{
  await prepare();
  const browser = await chromium.launch({headless:true,executablePath:process.env.CW_CHROME});
  try { await check(browser); }
  finally { await browser.close(); }
})().catch(error=>{
  console.error(error.name, error.stack?.match(/quality_api_ui\.cjs:\d+/)?.[0], error.message.split('\n')[0].replaceAll(admin||'','').slice(0,150));
  process.exitCode = 1;
});
