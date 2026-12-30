// Entirely intercepted, read-only browser contract checks. No network or service token required.
'use strict';
const { chromium } = require('playwright');
const { resolve } = require('node:path');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const origin = 'http://127.0.0.1:65534';
const prefix = '/admin/evaluations';
const sheets = ['dev','hold','copy'].map(id=>({
  id,name:id,key:id,revision:1,
  questions:[1,2,3,4].map(n=>({id:id+n,message:(id==='copy'?'dev':id)+' question '+n,
    expected:['通过'],abstain:false,inputs:{},reference:'通过',sources:[],skills:[],tools:[],forbidden:[],memories:[]}))
}));
const index=new Map();
const runs=new Map();
function batch(id,key,sheet,task,scores,alter=false) {
  const job={id,name:id,suiteId:sheet,mode:'LIVE',releaseId:'version-'+key,agentKey:key,
    status:'COMPLETED',total:4,done:4,judgeKey:'judge',judgeReleaseId:'independent'};
  const samples=task.map((score,n)=>{
    const runId=id+n;
    runs.set(runId,{runId,status:'completed',releaseId:job.releaseId,
      answer:alter&&n===0?'不同答案':'<b id="untrusted-lab">合成 '+n+'</b>'});
    return {trace:{id:sheet+(n+1),status:'completed',answer:'',runId},
      metrics:[{key:'task',score},{key:'judge',score:scores[n]/5}]};
  });
  index.set(id,{job,samples});
}
batch('a','old','dev',[1,0,0,1],[1,2,4,5]);
batch('b','new','dev',[1,1,1,1],[1,2,4,5],true);
batch('r','old','dev',[1,0,0,1],[1,2,4,5]);
batch('ha','old','hold',[1,0,1,0],[1,2,4,5]);
batch('hb','new','hold',[1,1,1,1],[1,2,4,5]);
batch('wrong','other','hold',[1,1,1,1],[1,2,4,5]);

async function check() {
  const browser=await chromium.launch({executablePath:process.env.CW_CHROME,headless:true});
  try {
    const page=await browser.newPage({viewport:{width:1366,height:900}});
    page.setDefaultTimeout(8000);
    const seen=[], errors=[];
    page.on('pageerror',e=>errors.push(e.message));
    page.on('dialog',d=>d.accept());
    await page.route('**/*',async route=>{
      const req=route.request(), url=new URL(req.url()), p=url.pathname;
      const json=data=>route.fulfill({json:data});
      try {
        assert.equal(url.origin,origin);
        assert.equal(req.method(),'GET');
        if(p==='/' || /^\/[a-z0-9-]+\.(css|js)$/.test(p)) {
          const file=resolve(__dirname,'../web',p==='/'?'index.html':p.slice(1));
          return route.fulfill({path:file,
            headers:{'Content-Security-Policy':"default-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'"}});
        }
        seen.push(p);
        if(p==='/v1/me') return json({user:'teacher',project:'sandbox',role:'OWNER',admin:true});
        if(p==='/admin/agents') return json([]);
        if(p==='/v1/agents') return json({items:[]});
        if(p===prefix+'/suites') return json(sheets);
        if(p===prefix+'/jobs') return json([...index.values()].map(x=>x.job));
        if(p.startsWith(prefix+'/jobs/')) return json(index.get(p.split('/').pop()));
        if(p.startsWith('/v1/runs/')) return json(runs.get(p.split('/').pop()));
        throw Error('Unexpected URL '+p);
      } catch (e) {errors.push(e.message);return route.fulfill({status:404});}
    });
    const by=id=>page.locator('#'+id);
    const press=id=>by(id).click();
    const select=(id,v)=>by(id).selectOption(v);
    const visible=(id,s)=>by(id).getByText(s).first().waitFor();
    async function download(id) {
      const file=page.waitForEvent('download');
      await press(id);
      return JSON.parse(fs.readFileSync(await (await file).path(),'utf8'));
    }
    const fits=async()=>assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
    await page.goto(origin);
    await by('token').fill('mock-user');
    await page.click('#login button');
    await page.click('[data-go=evaluations]');
    await page.click('[data-step=evLab]');
    await visible('xlSource',/教学数据/);
    const start=seen.length;
    // Smoke timing of rule + DOM + forced layout only. Alternate order and keep all 48 observations.
    const times=await page.evaluate(async()=>{
      const by=id=>document.getElementById(id);
      const run=async full=>{
        by('xlModesteps').checked=by('xlModescene').checked=full;
        const t=performance.now();
        by('xlGenerate').click();
        await Promise.resolve();
        if(by('xlVariants').querySelectorAll('input').length!==(full?12:4)) throw Error('variant count');
        by('xlVariants').getBoundingClientRect();
        return +(performance.now()-t).toFixed(3);
      };
      const groups={one:[],three:[]};
      for(let round=-1;round<12;round++) {
        for(const full of [false,true,true,false]) {
          const elapsed=await run(full);
          if(round>=0) groups[full?'three':'one'].push(elapsed);
        }
      }
      by('xlModesteps').checked=by('xlModescene').checked=true;
      return groups;
    });
    console.log('37 variant ms '+JSON.stringify(times));
    await press('xlGenerate');
    assert.equal(await by('xlVariants').locator('input').count(),12);
    const row=by('xlVariants').locator('input').first();
    await row.check();
    await by('xlVariants').locator('textarea').first().fill('青禾升级代号？请附规范。');
    assert.ok(!await row.isChecked());
    await row.check();
    const generated=await download('xlQuestionSave');
    assert.equal(generated.length,1);
    assert.equal(generated[0].expected[0],'QH73');
    await press('xlBlind');
    await press('xlScore');
    const calibration=await download('xlCalSave');
    assert.equal(calibration.baseline.mae,.25);
    assert.equal(calibration.ensemble.mae,0);
    assert.equal(calibration.peak,1);
    assert.equal(calibration.ensemble.spearman,1);
    assert.equal(calibration.alerts.length,1);
    await by('xlVariance').fill('1');
    assert.ok(await by('xlCalSave').isHidden());
    await press('xlScore');
    assert.deepEqual((await download('xlCalSave')).alerts,[]);
    for(let i=0;i<4;i++) await select('xlLabel'+i,'2');
    await press('xlScore');
    assert.equal((await download('xlCalSave')).ensemble.pearson,null);
    await press('xlLock');
    await by('xlIndependent').check();
    await press('xlValidate');
    const replay=await download('xlPlanSave');
    assert.equal(replay.selected,'db');
    assert.equal(replay.delta,-.25);
    assert.ok(replay.alerts.includes('存在逐题回退'));
    await fits();
    await page.setViewportSize({width:390,height:844});
    await fits();
    await press('xlTransfer');
    assert.equal(JSON.parse(await by('evQuestionJson').inputValue())[0].id,generated[0].id);
    assert.equal(await by('evSuiteVersion').inputValue(),'');
    assert.equal(seen.length,start);
    await page.click('[data-step=evLab]');
    await press('xlLive');
    await visible('xlSource',/当前项目/);
    await select('xlJudge','a');
    await select('xlRepeat',['r','b']);
    await press('xlBlind');
    await by('xlLabel0').waitFor();
    assert.equal(await by('untrusted-lab').count(),0);
    for(const [i,score] of [1,2,4,5].entries()) await select('xlLabel'+i,String(score));
    await press('xlScore');
    const comparison=await download('xlCalSave');
    assert.equal(comparison.changed,1);
    assert.equal(comparison.ensemble.n,3);
    assert.equal(comparison.ensemble.mae,0);
    assert.equal(seen.filter(p=>p.startsWith('/v1/runs/')).length,16);
    assert.ok(!JSON.stringify(comparison).includes('untrusted-lab'));
    await select('xlBase','a');
    await select('xlB','b');
    await select('xlTest','copy');
    await press('xlLock');
    await visible('notice',/重复题面/);
    await select('xlTest','hold');
    await press('xlLock');
    await by('xlHoldout').waitFor();
    assert.equal(seen.filter(p=>p.startsWith(prefix+'/jobs/h')).length,0);
    await select('xlTestBase','ha');
    await select('xlTestCandidate','wrong');
    await by('xlIndependent').check();
    await press('xlValidate');
    await visible('notice',/版本不一致/);
    assert.ok(await by('xlPlanSave').isHidden());
    await select('xlTestCandidate','hb');
    assert.ok(!await by('xlIndependent').isChecked());
    await by('xlIndependent').check();
    await press('xlValidate');
    await visible('xlOutcome',/完整门禁/);
    assert.deepEqual((await download('xlPlanSave')).alerts,[]);
    await fits();
    const study=await browser.newPage({viewport:{width:1366,height:900}});
    study.on('pageerror',e=>errors.push(e.message));
    await study.route('**/*',r=>r.request().url().startsWith('file:') ? r.continue() : r.abort());
    const docs=resolve(__dirname,'../docs');
    await study.goto(require('node:url').pathToFileURL(resolve(docs,'evaluation-37.html')).href);
    const links=await study.locator('a[href]').evaluateAll(nodes=>nodes.map(a=>a.getAttribute('href')));
    for(const link of links) {
      if(link.startsWith('#')) assert.equal(await study.locator(link).count(),1);
      else assert.ok(fs.existsSync(resolve(docs,link)),link);
    }
    for(const width of [1366,390,320]) {
      await study.setViewportSize({width,height:844});
      assert.ok(await study.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
      await study.selectOption('#variance','0.5');
      assert.match(await study.textContent('#judgeResult'),/方差超限/);
      await study.selectOption('#variance','1');
      assert.match(await study.textContent('#judgeResult'),/方差达标/);
      await study.selectOption('#pick','C');
      assert.ok(await study.isHidden('#actual'));
      await study.selectOption('#pick','B');
      assert.match(await study.textContent('#decision'),/下降 0.25/);
      assert.ok(await study.isVisible('#actual'));
    }
    console.log('PASS 37 offline lesson, links, grade and holdout controls, 1366 / 390 / 320');
    assert.deepEqual(errors,[]);
    console.log('PASS 37 variants, review, blind scoring, repeated judges, release checks, split, holdout, exports, GET only, 1366/390');
  } finally {await browser.close();}
}
check().catch(error=>{console.error(error);process.exitCode=1;});
