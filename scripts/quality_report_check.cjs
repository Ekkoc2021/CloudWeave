'use strict';
// Offline report. Recompute the evidence directly from the saved samples before exercising the UI.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const {resolve} = require('node:path');
const {fileURLToPath,pathToFileURL} = require('node:url');
const {chromium} = require('playwright');
const soak = require('../docs/verification/quality-soak.json');
const first = require('../docs/verification/quality-soak-original.json');
const transport = require('../docs/verification/quality-transport.json');
const bench = require('../docs/verification/quality-compare.json');
const live = require('../docs/verification/quality-live.json');
const rank = (values,p) => values.slice().sort((a,b)=>a-b)[Math.ceil(values.length*p/100)-1];

function verifyHour(soak) {
  assert.equal(soak.windows.length,60);
  assert.equal(soak.seconds,3600);
  assert.ok(soak.restored && soak.initial.pinned && soak.windows.at(-1).offset>=3600);
  assert.equal(soak.jarSha256,bench.jarSha256);
  const values=[],outcomes={};
  for(const w of soak.windows) {
    const local=[];
    for(const [ms,count] of Object.entries(w.histogram)) {
      assert.ok(Number.isSafeInteger(count) && count>0);
      local.push(...Array(count).fill(Number(ms)));
    }
    assert.ok(w.pinned && w.probeMs>0);
    assert.equal(w.success,local.length);
    assert.equal(w.p99,rank(local,99));
    for(const [k,n] of Object.entries(w.outcomes))outcomes[k]=(outcomes[k]||0)+n;
    values.push(...local);
  }
  assert.deepEqual(outcomes,soak.outcomes);
  assert.equal(values.length,soak.summary.success);
  for(const p of [50,95,99])assert.equal(soak.summary['p'+p],rank(values,p));
}

function verifyEvidence() {
  verifyHour(soak);
  verifyHour({...first,jarSha256:transport.firstHour.sha256AfterRun});
  assert.equal(first.outcomes.AssertionError,transport.firstHour.failures.length);
  for (const arm of transport.controls) {
    assert.equal(arm.requests,arm.final.requests-arm.initial.requests);
    assert.equal(arm.connections,arm.final.connections-arm.initial.connections);
    assert.ok(arm.requests>=arm.connections && arm.quotaRestored);
    assert.equal(arm.jarSha256,soak.jarSha256);
  }
  for(const arm of ['off','on']) {
    for(const [metric,summary] of Object.entries(bench.aggregateMs[arm])) {
      const ms=[1,2].flatMap(n=>bench.batches[arm+n].samplesMs[metric]);
      assert.deepEqual([ms.length,rank(ms,50),rank(ms,95)],summary);
    }
  }
  assert.ok(live.negativeBlocked && live.verifiedJson);
  assert.deepEqual(live.batches.map(b=>b.passed),[true,false]);
  for(const b of live.batches)assert.equal(b.tokens,b.samples.reduce((n,row)=>n+row.tokens,0));
}

async function check(browser) {
  const page=await browser.newPage({viewport:{width:1440,height:940}});
  const errors=[];
  page.on('pageerror',e=>errors.push(e.message));
  await page.route(/^https?:/,r=>{errors.push('External request');return r.abort();});
  await page.goto(pathToFileURL(resolve(__dirname,'../docs/quality-center.html')).href);
  const issues=await page.evaluate(()=>{
    const ids=[...document.querySelectorAll('[id]')].map(node=>node.id);
    const refs=[...document.links].map(node=>node.href);
    return {duplicates:ids.length-new Set(ids).size,refs,broken:refs.filter(uri=>{
      const link=new URL(uri);
      return link.pathname===location.pathname && link.hash && !document.querySelector(link.hash);
    })};
  });
  assert.equal(issues.duplicates,0);
  assert.deepEqual(issues.broken,[]);
  for(const ref of issues.refs)assert.ok(fs.existsSync(fileURLToPath(ref)),ref);
  const body=await page.innerText('body');
  assert.ok(!body.includes('@@') && body.includes(String(soak.summary.success)));
  assert.match(await page.innerText('#decision'),/JOINT_DENIED/);
  await page.uncheck('#east');
  assert.match(await page.innerText('#decision'),/ALLOW/);
  await page.selectOption('#approval','DUAL');
  assert.match(await page.innerText('#decision'),/REVIEW/);
  await page.check('#other');
  assert.match(await page.innerText('#decision'),/OBJECT_DENIED/);
  for(const [key,state] of Object.entries({same:'PASSED',edit:'READY',suite:'NOT_READY',bad:'FAILED',time:'EXPIRED'})) {
    await page.click('[data-key='+key+']');
    assert.ok((await page.innerText('#explain')).startsWith(state));
  }
  const table=await page.locator('#bench tr').evaluateAll(rows=>rows.map(row=>[...row.cells].slice(1).map(c=>Number(c.innerText))));
  const keys=['json','sse','async','state','reuse','live'];
  assert.deepEqual(table,keys.map(k=>[...bench.aggregateMs.off[k],...bench.aggregateMs.on[k].slice(1)]));
  for(const layer of [0,1,2])await page.click('[data-layer="'+layer+'"]');
  await page.click('#worst');
  assert.ok((await page.innerText('#sample')).includes('P99 '+Math.max(...soak.windows.map(w=>w.p99))+' ms'));
  for(const [round,data] of [['first',first],['second',soak]]) {
    await page.click('[data-round="'+round+'"]');
    assert.ok((await page.innerText('#roundText')).includes(String(data.summary.success)));
    for(const [index,w] of data.windows.entries()) {
      const sample=await page.evaluate(i=>{
        const input=document.querySelector('#minute');
        input.value=i;
        input.dispatchEvent(new Event('input'));
        return document.querySelector('#sample').innerText;
      },index+1);
      assert.ok(sample.includes('P99 '+w.p99+' ms') && sample.includes(w.rps+' 次/秒') && sample.includes(w.probeMs+' ms'));
    }
  }
  await page.evaluate(()=>document.querySelectorAll('details').forEach(d=>d.open=true));
  for(const width of [1440,960,390,320]) {
    await page.setViewportSize({width,height:910});
    assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'overflow '+width);
  }
  assert.deepEqual(errors,[]);
  console.log('PASS offline links, decisions, 120 windows, percentiles, raw comparison, real totals, 1440/960/390/320');
}

(async()=>{
  verifyEvidence();
  const browser=await chromium.launch({headless:true,executablePath:process.env.CW_CHROME});
  try { await check(browser); } finally { await browser.close(); }
})().catch(e=>{console.error(e);process.exitCode=1;});
