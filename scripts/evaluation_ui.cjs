// Default mode intercepts every request in Chromium. No models, server or credentials required.
// --live-local creates a synthetic suite, two REPLAY jobs and one review in an isolated lab.
'use strict';
const { chromium } = require('playwright');
const assert = require('node:assert/strict');
const { resolve } = require('node:path');
const { randomUUID } = require('node:crypto');

const live = process.argv.includes('--live-local');
const endpoint = live ? process.env.CW_TEST_URL : 'http://127.0.0.1:65534';
if (live && (process.env.CW_SOAK !== 'isolated' || !/^http:\/\/127\.0\.0\.1:\d+$/.test(endpoint) ||
    !process.env.CW_ADMIN_TOKEN)) throw Error('Use an isolated loopback lab and administrator token.');
const rawLabel = '<b id="untrusted-text">仅作文本</b>';
const path = '/admin/evaluations';

async function mock(page, errors) {
  const suites=Array.from({length:51},(_,i)=>({id:randomUUID(),name:'历史样例',key:'seed',revision:51-i,
    questions:[],policy:{requiredMetrics:[]}}));
  const jobs=Array.from({length:101},(_,i)=>({id:randomUUID(),name:'历史任务 '+i,mode:'REPLAY',
    suiteId:suites[0].id,status:'CANCELLED',done:0,total:3,createdAt:new Date().toISOString()}));
  const records=new Map();
  const counters={writes:0,reviews:0,requests:[],pending:true};
  await page.route('**/*',async route=>{
    const req=route.request(), url=new URL(req.url());
    const p=url.pathname;
    const json=data=>route.fulfill({json:data});
    const payload=req.postDataJSON();
    const createdAt=new Date().toISOString();
    try {
      assert.equal(url.origin,endpoint);
      if(p==='/' || /^\/[a-z0-9-]+\.(css|js)$/.test(p)) {
        return route.fulfill({
          path:resolve(__dirname,'../web',p==='/'?'index.html':p.slice(1)),
          headers:{'Content-Security-Policy':"default-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'"}
        });
      }
      if(req.method()==='GET' && p==='/learn/status')return json({enabled:true});
      if(req.method()==='GET' && p==='/identity/status')return json({initialized:true,setupEnabled:false});
      if(req.method()==='GET' && p==='/v1/inbox/messages'){
        assert.ok(['Bearer admin','Bearer viewer'].includes(req.headers().authorization));
        return json({items:[],unread:0});
      }
      const admin=req.headers().authorization==='Bearer admin';
      if(p==='/v1/me') return json({admin,role:admin?'OWNER':'VIEWER',user:'worker',project:'lab'});
      if(p==='/admin/agents') return json([]);
      if(p==='/v1/agents') return json({items:[
        {name:'助手',agentKey:'answer',mode:'RAG'},{name:'裁判',agentKey:'judge',mode:'CHAT'}]});
      assert.ok(admin);
      const offset=Number(url.searchParams.get('offset'));
      if(p===path+'/suites') {
        if(!payload) return json(suites.slice(offset,offset+50));
        assert.deepEqual(payload.policy.requiredMetrics.sort(),['abstention','execution','task']);
        assert.equal(payload.policy.maxCostNano,5000000000);
        assert.equal(payload.questions.length,3);
        counters.writes++;
        const saved={...payload,id:randomUUID(),revision:payload.expectedRevision+1,createdAt};
        suites.unshift(saved);
        return json(saved);
      }
      if(p===path+'/jobs') {
        if(!payload) return json(jobs.slice(offset,offset+100));
        const key=req.headers()['idempotency-key'];
        assert.ok(key);
        counters.requests.push(key);
        if(counters.pending) {
          counters.pending=false;
          return route.fulfill({status:503,json:{message:'临时中断'}});
        }
        const id=randomUUID(), traces=payload.traces;
        const isLive=!!payload.agentKey;
        const job={id,name:payload.name,suiteId:payload.suiteId,priority:0,status:isLive?'RUNNING':'COMPLETED',
          done:isLive?0:3,total:3,mode:isLive?'LIVE':'REPLAY',createdAt};
        jobs.unshift(job);
        if(isLive) {
          assert.equal(payload.agentKey,'answer');
          assert.equal(payload.judgeKey,'judge');
          assert.ok(!traces);
          records.set(id,{job,samples:[],report:null,reviews:[]});
        } else {
          const passed=traces[2].abstained;
          const report={
            total:3,completed:3,failed:0,tokens:363,costNano:1500000,p50Ms:432,p95Ms:454,p99Ms:454,
            passed,alerts:passed?[]:['应拒答却作答'],
            metrics:[{key:'task',required:true,measured:3,coverage:1,score:passed?1:1/3,status:passed?'PASS':'LOW'}],
            tasks:passed?[]:[{key:'task',layer:'提示词',gap:.5,priority:'HIGH',problem:'答错',cases:['demo-policy'],
              suggestion:'校验事实',verify:'重测'}]
          };
          const samples=traces.map(trace=>({trace,metrics:[{key:'task',score:1,reason:rawLabel}]}));
          records.set(id,{job,samples,report,reviews:[]});
        }
        return json(job);
      }
      const [,id,sub]=p.match(/\/jobs\/([^/]+)(?:\/(\w+))?$/);
      const record=records.get(id);
      if(sub==='cancel') record.job.status='CANCELLED';
      if(sub==='compare') {
        assert.ok(records.has(url.searchParams.get('baseline')));
        return json({passed:record.report.passed,alerts:[],improved:1,regressed:0,unchanged:0,
          deltas:[{key:'task',before:1/3,after:1,change:2/3,paired:3,regressions:[]}]});
      }
      if(sub==='review') {
        counters.reviews++;
        assert.equal(payload.decision,'ACCEPT');
        const review={...payload,createdAt};
        record.reviews.push(review);
        return json(review);
      }
      return json(record);
    } catch(e) {
      errors.push(req.method()+' '+url.pathname+' '+e.message);
      return route.fulfill({status:500,json:{message:'mock mismatch'}});
    }
  });
  return counters;
}

async function run() {
  const browser=await chromium.launch({executablePath:process.env.CW_CHROME,headless:true});
  try {
    const page=await browser.newPage({viewport:{width:1366,height:900}});
    page.setDefaultTimeout(live?60000:6000);
    const errors=[];
    const counters=live?null:await mock(page,errors);
    page.on('pageerror',e=>errors.push(e.message));
    page.on('dialog',d=>d.accept());
    const by=id=>page.locator('#'+id);
    const fits=async()=>assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
    async function login(token) {
      await page.goto(endpoint);
      await by('token').fill(token);
      await page.click('#login button');
      await by('home').waitFor();
    }
    if(!live) {
      await login('viewer');
      assert.equal(await page.locator('[data-go=evaluations]').isVisible(),false);
    }
    await login(live?process.env.CW_ADMIN_TOKEN:'admin');
    const duplicates=await page.locator('[id]').evaluateAll(nodes=>{
      const ids=nodes.map(n=>n.id);
      return ids.filter((id,i)=>ids.indexOf(id)!==i);
    });
    assert.deepEqual(duplicates,[],'duplicate controls: '+duplicates.join(', '));
    await page.click('[data-go=evaluations]');
    if(!live) {
      await by('evMoreSuites').click();
      await by('evMoreJobs').click();
      await by('evPaging').waitFor({state:'hidden'});
      assert.equal(await by('evSuiteVersion').locator('option').count(),52);
      assert.equal(await by('evJobList').locator('button').count(),101);
    }
    await by('evDemo').click();
    await by('evQuestionList').locator('button').nth(1).click();
    assert.equal(JSON.parse(await by('evInputs').inputValue()).workOrderId,'WO-21');
    await fits();
    if(!live) {
      await page.click('#evSuite summary >> nth=0');
      await by('evQuestionPreview').click();
      const json=await by('evQuestionJson').inputValue();
      await by('evQuestionJson').fill('[{"id":"bad"}]');
      await by('evQuestionLoad').click();
      assert.equal(await by('evQuestionList').locator('button').count(),3);
      await by('evQuestionFile').setInputFiles({name:'demo.json',mimeType:'application/json',buffer:Buffer.from(json)});
      await page.waitForFunction(()=>document.querySelector('#evQuestionJson').value.includes('demo-ticket'));
      await by('evQuestionLoad').click();
      await by('evAdd').click();
      await by('evRemove').click();
      assert.equal(await by('evQuestionList').locator('button').count(),3);
    }
    await by('evSave').click();
    await by('evReplayA').click();
    assert.match(await by('evTraceOrigin').innerText(),/合成基线 A/);
    await by('evSubmit').click();
    if(!live) {
      await by('evAbandon').waitFor();
      await by('evSubmit').click();
    }
    await by('evReport').getByText('未通过验收',{exact:true}).waitFor();
    const baseline=await page.locator('#evJobList button[aria-pressed=true]').innerText();
    assert.ok(baseline.includes('合成基线 A'));
    if(!live) await by('evReport').getByRole('button',{name:'查看 demo-policy'}).click();
    else await page.click('#evRaw summary >> nth=0');
    await by('evSample').selectOption('demo-unknown');
    await by('evEvidence').getByText('18:00',{exact:true}).waitFor();
    if(!live) {
      assert.ok((await by('evEvidence').textContent()).includes(rawLabel));
      assert.equal(await by('untrusted-text').count(),0);
      assert.equal(counters.requests[0],counters.requests[1]);
    }
    await by('evRetest').click();
    await by('evReplayB').click();
    assert.match(await by('evTraceOrigin').innerText(),/合成改进 B/);
    await by('evSubmit').click();
    await by('evReport').getByText('验收通过',{exact:true}).waitFor();
    const selected=await by('evBaseline').locator('option').filter({hasText:'合成基线 A'}).first().getAttribute('value');
    await by('evBaseline').selectOption(selected);
    await by('evReview').waitFor();
    assert.ok(await by('evCompareSave').isVisible());
    await by('evDecision').selectOption('ACCEPT');
    await by('evNote').fill('合成复测。纠正代号并对无依据问题拒答。');
    await page.setViewportSize({width:390,height:844});
    await fits();
    await page.click('#evReview button[type=submit]');
    await by('evReviews').getByText('合成复测。纠正代号并对无依据问题拒答。',{exact:true}).waitFor();
    await fits();
    if(!live) {
      await by('evBaseline').selectOption(selected);
      await by('evCompare').getByText(/已有评审记录/).waitFor();
      assert.ok(await by('evReview').isHidden());
      assert.equal(counters.reviews,1);
      assert.equal(counters.writes,1);
      assert.notEqual(counters.requests[1],counters.requests[2]);
      await by('evRetest').click();
      await by('evMode').selectOption('LIVE');
      await by('evAgent').selectOption('answer');
      await by('evJudge').selectOption('judge');
      await by('evSubmit').click();
      assert.equal(counters.requests.length,3);
      await by('evConsent').check();
      await by('evSubmit').click();
      await by('evCancel').click();
      await by('evMeta').getByText(/已取消/).waitFor();
    }
    await page.click('[data-step=evSuite]');
    await fits();
    await by('evDemo').click();
    await by('evRubric').check();
    const judgeBox=page.locator('#evRequired input[value="judge"]');
    assert.ok(await judgeBox.isChecked() && await judgeBox.isDisabled());
    await by('evRubric').uncheck();
    assert.ok(!(await judgeBox.isChecked()) && !(await judgeBox.isDisabled()));
    await by('evRubric').check();
    await by('evInstruction').fill('先说结论');
    await by('evRole').fill('只读客服');
    await by('evAxis-roleConsistency').fill('0.95');
    await fits();
    if(live){
      const pending=page.waitForResponse(r=>r.url().endsWith('/suites')&&r.request().method()==='POST'&&r.ok());
      await by('evSave').click();
      const suite=await (await pending).json();
      assert.equal(suite.policy.rubric.minimums.roleConsistency,.95);
      await by('evTarget').waitFor();
      assert.equal(await by('evMode').inputValue(),'LIVE');
      assert.equal(await by('evMode').locator('option:disabled').count(),2);
      assert.ok(await by('evJudge').evaluate(n=>n.required));
      assert.ok(!await by('evConsent').isChecked());
      await page.click('[data-step=evSuite]');
      assert.equal(await by('evAxis-roleConsistency').inputValue(),'0.95');
    }
    assert.deepEqual(errors,[]);
    console.log('PASS evaluation '+(live?'isolated replay':'mock, ACL, pagination, import, retry, escaping, live consent and cancellation')+
      ', two reports, compare, review, 1366 / 390');
  } finally {await browser.close();}
}
run().catch(error=>{console.error(error.message);process.exitCode=1;});
