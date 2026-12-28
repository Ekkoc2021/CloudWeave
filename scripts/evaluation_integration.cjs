// Run after evaluation_real.py --balanced on a clean lab and evaluation_extended.py.
// No live submission. A synthetic external bundle is imported into the same isolated lab.
'use strict';
const { chromium } = require('playwright');
const assert = require('node:assert/strict');
async function main(){
  const url=process.env.CW_TEST_URL, token=process.env.CW_ADMIN_TOKEN;
  assert.ok(/^http:\/\/127\.0\.0\.1:\d+$/.test(url) && token && process.env.CW_SOAK==='isolated');
  const browser=await chromium.launch({executablePath:process.env.CW_CHROME,headless:true});
  try {
    const page=await browser.newPage({viewport:{width:1366,height:940}});
    const errors=[];
    page.on('pageerror',e=>errors.push(e.message));
    page.on('dialog',d=>d.accept());
    page.setDefaultTimeout(8000);
    const by=id=>page.locator('#'+id);
    await page.goto(url);
    await by('token').fill(token);
    await page.click('#login button');
    await by('home').waitFor();
    const loaded=page.waitForResponse(r=>r.url().endsWith('/admin/evaluations/jobs') && r.ok());
    await page.click('[data-go=evaluations]');
    const jobs=await (await loaded).json();
    const judges=jobs.filter(j=>j.mode==='LIVE' && j.total===4 && j.judgeKey?.startsWith('reviewer-')
       && j.agentKey?.startsWith('compact-') && j.status==='COMPLETED');
    const target=judges.find(j=>judges.filter(k=>k.suiteId===j.suiteId).length>=3);
    assert.ok(target, 'first run evaluation_real.py --balanced');
    await page.click('[data-step=evLab]');
    await by('xlLive').click();
    await page.waitForFunction(()=>document.querySelector('#xlSource').textContent.includes('当前项目'));
    await by('xlSuite').selectOption(target.suiteId);
    await by('xlJudge').selectOption(target.id);
    await by('xlRepeat').selectOption(judges.filter(j=>j.suiteId===target.suiteId && j.id!==target.id).map(j=>j.id));
    await by('xlBlind').click();
    for(let i=0;i<4;i++) await by('xlLabel'+i).selectOption('5'); // UI plumbing only, not human labels
    await by('xlScore').click();
    await by('xlCalSave').waitFor();
    console.log('PASS real run lookup, repeated answers, test labels and calibration UI');

    await page.click('[data-step=evRun]');
    await by('evMode').selectOption('EXTERNAL');
    await by('evTarget').selectOption(target.suiteId);
    const dl=page.waitForEvent('download');
    await by('evManifest').click();
    const payload=JSON.parse(await require('node:fs/promises').readFile(await (await dl).path(),'utf8'));
    assert.equal(payload.cases.length,4);
    for (const c of payload.cases) assert.deepEqual(Object.keys(c).sort(),['id','inputs','message']);
    await by('evJobName').fill('external UI synthetic');
    const file={suiteId:payload.suiteId,external:{alias:'portal',revision:'v1',adapter:'HTTP_JSON',
      tokensKnown:false,costKnown:false},traces:payload.cases.map(c=>({id:c.id,answer:'unrelated',
      status:'completed',latencyMs:9,tokens:0,costNano:0,abstained:false}))};
    await by('evCaptureFile').setInputFiles({name:'capture.json',mimeType:'application/json',
      buffer:Buffer.from(JSON.stringify(file))});
    await page.waitForFunction(()=>document.querySelector('#evCapture').value.includes('portal'));
    await by('evSubmit').click();
    await by('evInsights').locator(':scope > summary').click();
    assert.match(await by('evReport').innerText(),/计量不全/);
    await by('evAnalyze').click();
    await by('evTrendResult').locator('table').first().waitFor();
    assert.match(await by('evMeta').innerText(),/portal/);
    for(const width of [1366,390]){
      await page.setViewportSize({width,height:904});
      assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
    }
    assert.deepEqual(errors,[]);
    console.log('PASS blind manifest, external import, unknown cost, decisions on Spring and mobile');
  } finally { await browser.close(); }
}
main().catch(e=>{console.error(e.message);process.exitCode=1;});
