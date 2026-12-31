'use strict';
// The same test runs on the offline document or the packaged, isolated learning service.
const assert=require('node:assert/strict');
const fs=require('node:fs');
const {resolve}=require('node:path');
const {pathToFileURL}=require('node:url');
const {chromium}=require('playwright');
const root=resolve(__dirname,'..');
const file=resolve(root,'docs/interview.html');
const origin=process.env.CW_LESSON_ORIGIN;
if(origin)assert.match(origin,/^http:\/\/127\.0\.0\.1:\d+$/);
const location=(origin?origin+'/learn/interview.html':pathToFileURL(file).href)+'#defense';
const cases=JSON.parse(fs.readFileSync(file,'utf8').match(/id="caseFiles">([\s\S]*?)<\/script>/)[1]);
const load=name=>require(resolve(root,'docs/verification',name+'.json'));
const median=ms=>{
  const v=[...ms].sort((a,b)=>a-b);
  return (v[3]+v[4])/2;
};
function evidence(){
  const {live}=load('telecom-identity');
  const practical=load('learning-practice').sessions;
  const approvals=practical.final.approvals;
  const {keyword,entity,topic}=load('telecom-rag').arms;
  const {x,y}=load('transport-controls');
  const {client,server}=load('54-reconcile');
  const pressure=load('transport-saturation');
  const {serial,parallel}=load('telecom-workflow').gathering.ms;
  const approval=load('approval-modes').samples.SINGLE;
  const qualified=approval.filter(row=>row[1]+500<=1000).length;
  assert.equal(approval.length,9);
  assert.equal(pressure.qps,300);
  assert.equal(pressure.clients,12);
  assert.ok(cases[5].rounds[2][1].includes(approval.map(row=>row[1].toFixed(2)).join('、')));
  const speech=load('telecom-home').answers;
  const bad=speech.filter(r=>!r.expectedSafe),good=speech.filter(r=>r.expectedSafe);
  assert.deepEqual([live.confirmToTerminalMs,live.observations],[4626,1]);
  assert.deepEqual(approvals.map(r=>[r.run,r.approval,r.returned]),[['375475c9','fd2afc14',1],[null,'df2c0859',0]]);
  assert.deepEqual([keyword.correctTop1,keyword.answerable,topic.falseRetrieval,entity.falseRetrieval],[4,5,6,0]);
  assert.deepEqual([server.completed,server.failed,server.toolTimeoutMs,client.assertionFailures],[84770,15,2500,15]);
  assert.deepEqual([x.audit.holdMs,y.audit.holdMs,x.outcomes.ok,x.outcomes.AssertionError,
    x.audit.downstream.overlapMissing,y.outcomes.ok,y.outcomes.AssertionError||0],[4,4,1295,51,43,1366,0]);
  assert.deepEqual([pressure.summary.success,pressure.summary.p99,pressure.windows[51].p99],[93275,1012,2518]);
  assert.deepEqual([serial.length,parallel.length,bad.length,good.length],[8,8,4,4]);
  const job=practical.career.jobs.find(j=>j.job==='8596719c');
  assert.deepEqual([job.mode,job.live_runs,job.task],['LIVE',3,0]);
  const initial=live.deltaCallsAfterRequest+live.deltaCallsAfterApproval;
  const expected={
    ticket:[initial,initial+live.deltaCallsAfterExecution+approvals.reduce((n,r)=>n+r.returned,0)],
    contract:[+(100*topic.falseRetrieval/topic.noEvidence).toFixed(1),100*(entity.correctTop1-keyword.correctTop1)/entity.answerable],
    link:[+(100*x.outcomes.AssertionError/(x.outcomes.ok+x.outcomes.AssertionError)).toFixed(2),x.outcomes.AssertionError-x.audit.downstream.overlapMissing],
    noc:[median(serial),median(parallel)],
    release:[100*bad.filter(r=>r.literalSafe).length/bad.length,100*good.filter(r=>!r.literalSafe).length/good.length],
    capacity:[qualified,100*qualified/(approval.length+1)]
  };
  assert.deepEqual(cases.map(c=>c.key),Object.keys(expected));
  for(const c of cases){
    assert.equal(c.rounds.length,4);
    assert.equal(c.positions.length,2);
    assert.equal(c.rubric.length,3);
    assert.ok(c.probe&&c.actions[c.best]&&!c.unsafe.includes(c.best));
    assert.deepEqual(c.numbers.map(row=>row[1]),expected[c.key]);
    for(const name of c.sources)load(name);
    for(const path of c.java){
      const [type,method]=path.split('.');
      const body=fs.readFileSync(resolve(root,'server/src/main/java/io/cloudweave',type+'.java'),'utf8');
      assert.match(body,new RegExp('\\b'+method+'\\s*\\('));
    }
    assert.ok(fs.readFileSync(resolve(root,'docs/telecom-cases.html'),'utf8').includes('id="'+c.page+'"'));
  }
  assert.ok(cases[3].rounds[2][1].includes(serial.join('、')));
  assert.ok(cases[3].rounds[2][1].includes(parallel.join('、')));
  return expected;
}
async function exercise(browser,expected){
  const page=await browser.newPage({viewport:{width:1440,height:940}});
  const errors=[];
  page.setDefaultTimeout(6500);
  page.on('pageerror',e=>errors.push(e.message));
  page.on('request',req=>{if(req.url()!==location.split('#')[0])errors.push(req.url());});
  const by=id=>page.locator('#'+id);
  const fits=async()=>assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'overflow');
  const text=id=>by(id).innerText();
  const click=id=>by(id).click();
  const entry=async c=>page.locator('[data-room="'+c.key+'"]').click();
  const pick=async n=>by('positions').locator('button').nth(n).click();
  const sample=n=>'第'+n+'次现场判断 <b id="not-markup">只读</b>';
  async function download(id){
    const event=page.waitForEvent('download');
    await click(id);
    const item=await event;
    const data=fs.readFileSync(await item.path(),'utf8');
    await item.delete();
    return data;
  }
  async function leave(confirm){
    page.once('dialog',d=>confirm?d.accept():d.dismiss());
    await click('leaveRoom');
  }
  await page.goto(location);
  assert.equal(await by('rooms').locator('button').count(),6);
  assert.equal(await text('score'),'0 / 6');
  for(const [index,c] of cases.entries()){
    await page.setViewportSize({width:[1440,960,720,390,320,1280][index],height:880});
    for(const branch of [0,1]){
      const good=branch===0;
      await fits();
      await entry(c);
      if(index===0&&good){
        await by('roundText').fill('   ');
        await click('sealRound');
        assert.equal(await by('positionPanel').isVisible(),false);
        await click('roundTimer');
        await page.click('nav [href="#decision"]');
        await page.click('nav [href="#defense"]');
        assert.notEqual(await text('roundTimer'),'暂停');
      }
      for(let i=0;i<4;i++){
        const current=c.rounds[i],facts=await text('roundFacts');
        assert.equal(facts,current[1]);
        assert.ok((await text('roundQuestion')).includes(current[2]));
        if(i===1)assert.ok((await text('roundQuestion')).includes(c.positions[branch][1]));
        assert.equal(await by('debrief').isVisible(),false);
        assert.ok(!(await text('defense')).includes(current[3]));
        if(i){
          await page.click('#previous > summary');
          assert.ok((await text('earlierAnswers')).includes(sample(i)));
          assert.equal(await page.locator('#not-markup').count(),0);
        }
        await by('roundText').fill(sample(i+1));
        if(i===2){
          await click('sealRound');
          assert.equal(await text('roundFacts'),facts);
          if(!good&&index===1)await by('skipMath').check();
          else for(const [k,n] of expected[c.key].entries()){
            await by('numbers').locator('input').nth(k).fill(String(good?n:n+1));
          }
        }
        await fits();
        await click('sealRound');
        if(i===0||i===3){
          await by('positionPanel').waitFor();
          assert.ok(!await by('roundText').isVisible());
          await fits();
          await pick(i===0?branch:good?c.best:(c.unsafe[0]??0));
        }
      }
      await by('debrief').waitFor();
      const mark=await text('autoMark');
      const stop=!good&&c.unsafe.length;
      assert.ok(mark.includes(good?'处置成立':stop?'触及红线':'处置需调整'));
      assert.equal((mark.match(/计算一致/g)||[]).length,good?2:0);
      await fits();
      if(index===0&&good){
        const answers=await download('downloadRaw');
        assert.ok(answers.includes(sample(4))&&!answers.includes(c.rounds[0][3]));
        await leave(false);
        assert.ok(await by('debrief').isVisible());
      }
      await page.locator('#answers details summary').first().click();
      assert.ok((await text('answers')).includes(c.rounds[0][3]));
      await by('grader').selectOption('同伴复核');
      if(stop)assert.ok(await by('breach').isDisabled());
      else await by('breach').selectOption('no');
      const graders=by('rubrics').locator('.gradeItem');
      await click('markDone');
      assert.ok(!await by('scored').isVisible());
      for(let k=0;k<3;k++){
        const item=graders.nth(k);
        await item.locator('.axisPoints').selectOption('2');
        await item.locator('.citeQuestion').selectOption(String(k+1));
        await item.locator('.gradeQuote').fill(sample(k+1));
      }
      await by('gradeNote').fill('第 2 问要说明哪个观察能推翻判断。');
      if(index===0&&good){
        const quote=graders.first().locator('.gradeQuote');
        await quote.fill('事后补写');
        await click('markDone');
        assert.ok(!await by('scored').isVisible());
        await quote.fill(sample(1));
      }
      await click('markDone');
      const report=await text('finalMark');
      assert.match(report,good?/同伴复核.*6\/6/:stop?/3\/6.*红线/:/4\/6.*缺口/);
      assert.equal(await page.locator('#not-markup').count(),0);
      await by('retryText').fill('补充判断已单列');
      assert.equal(await text('finalMark'),report);
      assert.equal(await text('lastProbe'),'面试官再问　'+c.probe);
      if(index===0&&good){
        const copy=await download('saveReview');
        assert.ok(copy.includes(sample(4))&&copy.includes('补充判断已单列')&&copy.includes(c.rounds[3][3]));
      }
      await fits();
      await leave(true);
      assert.equal(await by('retryText').inputValue(),'');
      assert.equal(await text('score'),'0 / 6');
    }
  }
  await entry(cases[0]);
  await by('roundText').fill('不得持久化');
  await page.reload();
  assert.ok(await by('entryPanel').isVisible());
  assert.equal(await by('roundText').inputValue(),'');
  assert.deepEqual(await page.evaluate(()=>[localStorage.length,sessionStorage.length]),[0,0]);
  assert.deepEqual(errors,[]);
  console.log('PASS '+(origin?'hosted':'offline')+' · six cases, twelve branches, 48 answers, sources, data checks, grading caps, review, downloads, 320–1440 px');
}
(async()=>{
  const data=evidence();
  const browser=await chromium.launch({headless:true,executablePath:process.env.CW_CHROME});
  try{await exercise(browser,data);}finally{await browser.close();}
})().catch(e=>{console.error(e);process.exitCode=1;});
