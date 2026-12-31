// Offline Chromium regression for quality-api.js and the real invoke.mjs parser.
// Every browser request is fulfilled in memory. No app, model, lab or credentials required.
'use strict';
const assert = require('node:assert/strict');
const {resolve} = require('node:path');
const {randomUUID} = require('node:crypto');
const {chromium} = require('playwright');

const root = resolve(__dirname, '../../..');
const origin = 'http://127.0.0.1:65534';
const key = 'local-agent';
const policy = {mode:'AUTO', reasoning:'STREAM', steps:'OFF', answer:'STREAM'};
const contract = {apiOutput:policy, releaseId:randomUUID(), fields:[]};
const shell = '<!doctype html><meta charset="utf-8"><link rel="stylesheet" href="/quality-api.css">' +
  '<main></main><script src="/quality-api.js"></script><script>' +
  'const me={user:"viewer"},token="",keyPattern=/^local-agent$/;' +
  'const api=async()=>(' + JSON.stringify(contract) + ');' +
  'function make(tag,text="",css=""){const el=document.createElement(tag);' +
  'el.className=css;el.textContent=text;return el;}' +
  'qualityApi(document.querySelector("main"),"local-agent",{},()=>true);</script>';

async function check(browser) {
  const page = await browser.newPage({viewport:{width:390,height:880},serviceWorkers:'block'});
  page.setDefaultTimeout(5000);
  const errors = [];
  page.on('pageerror', e => errors.push(e.name));
  let run, pieces, snapshot;
  const files = new Map([['/quality-api.js','web/quality-api.js'], ['/quality-api.css','web/quality-api.css'],
    ['/invoke.mjs','integrations/agent/invoke.mjs']]);
  await page.route('**/*', async route => {
    const url = new URL(route.request().url());
    if (url.origin !== origin) return route.abort();
    if (url.pathname === '/') return route.fulfill({contentType:'text/html',body:shell});
    if (files.has(url.pathname)) return route.fulfill({path:resolve(root, files.get(url.pathname)),
      contentType:url.pathname.endsWith('.css')?'text/css':'text/javascript'});
    if (url.pathname === '/v1/agents/' + key + '/invoke') {
      run = {runId:randomUUID(),agentKey:key,releaseId:contract.releaseId,status:'completed',answer:'工单已受理'};
      const result = {run,apiOutput:policy,...snapshot};
      if (url.search === '?stream=false') return route.fulfill({json:result});
      const events = [{type:'run.started'}, ...pieces.map(p=>({type:'reasoning.delta',...p})),
        {type:'answer.delta',text:run.answer}, {type:'run.completed',result}];
      const body = events.map((e,i) => 'data: ' + JSON.stringify({...e,seq:i+1,runId:run.runId}) + '\n\n').join('');
      return route.fulfill({contentType:'text/event-stream',body});
    }
    if (url.pathname === '/v1/runs/' + run?.runId + '/result')
      return route.fulfill({json:{run,apiOutput:policy,...snapshot}});
    errors.push('unexpected route');
    return route.abort();
  });
  const by = name => page.locator('#qaApi' + name);
  const notice = by('ReasoningNotice');
  await page.goto(origin);
  await by('Consent').check();
  await by('Message').fill('合成联调');
  async function send(mode, events, result = {}) {
    pieces = events;
    snapshot = result;
    await by('Mode').selectOption(mode);
    await Promise.all([page.waitForResponse(r=>r.url().includes('/invoke?')), by('Send').click()]);
    await by('Ids').filter({hasText:run.runId}).waitFor();
    await by('Status').filter({hasText:'已完成'}).waitFor();
    assert.equal(await by('Answer').textContent(), run.answer);
    assert.ok(await by('Notes').isHidden(), 'fold should stay closed');
  }
  await send('SSE', [{text:'甲'},{},{text:'乙'}]);
  assert.ok(await notice.isVisible());
  assert.match(await notice.innerText(), /缺失/);
  assert.equal(await by('Notes').textContent(), '甲乙');
  snapshot = {reasoning:[{text:'甲'},{text:'补'},{text:'乙'}],reasoningIncomplete:false};
  await by('Result').click();
  await notice.waitFor({state:'hidden'});
  assert.equal(await by('Notes').textContent(), '甲补乙');

  await send('SSE', [{text:'片段',truncated:true},{text:'保留'}]);
  assert.match(await notice.innerText(), /截断/);
  assert.doesNotMatch(await notice.innerText(), /缺失/);
  assert.equal(await by('Notes').textContent(), '片段保留');
  await send('SSE', [{},{text:'末尾',truncated:true},{}]);
  assert.match(await notice.innerText(), /缺失.*截断/);
  await send('SSE', [{text:'完整'}]);
  assert.ok(await notice.isHidden());
  assert.equal(await by('Notes').textContent(), '完整');

  await send('JSON', [], {reasoning:[],reasoningIncomplete:true});
  assert.match(await notice.innerText(), /暂不可用/);
  assert.equal(await by('Notes').textContent(), '');
  await send('JSON', [], {reasoning:[{text:'保留',truncated:true}],reasoningIncomplete:true});
  assert.match(await notice.innerText(), /截断/);
  assert.equal(await by('Notes').textContent(), '保留');
  await send('JSON', [], {apiOutput:{...policy,reasoning:'OFF'},reasoningIncomplete:true});
  assert.ok(await notice.isHidden());
  assert.equal(await notice.textContent(), '');
  assert.equal(await by('Notes').textContent(), '');
  assert.deepEqual(errors, []);
  console.log('PASS offline SSE missing/truncated, refresh recovery, fresh session, JSON and hidden channel');
}

(async () => {
  const browser = await chromium.launch({headless:true,executablePath:process.env.CW_CHROME});
  try {await check(browser);}
  finally {await browser.close();}
})().catch(e=>{console.error(e);process.exitCode=1;});
