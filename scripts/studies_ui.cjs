// Only the isolated synthetic fixture, after evaluation_admission_check.py.
// Optional first argument is a fresh evaluation_memory_lifecycle.py output from the same fixture.
'use strict';
const { chromium } = require('playwright');
const assert = require('node:assert/strict');
const fs = require('node:fs');

async function checkLifecycle(page,by){
  const submit=async (match,paired)=>{
    await by('studySubmit').click();
    await by('studyResult').waitFor();
    await page.waitForSelector('#studyForm:not([inert])');
    assert.match(await page.locator('#studyResult h3').innerText(),match);
    const detail=JSON.parse(await page.locator('#studyResult pre').textContent());
    assert.equal(detail.matchedReplay,paired);
    assert.equal(detail.steps.length,6);
    return detail;
  };
  const input=JSON.parse(await by('studyInput').inputValue());
  assert.equal(input.minReads,2);
  assert.equal(input.probes[3].stage,'UPDATED');
  input.probes[3].reply='BOTH';
  await by('studyInput').fill(JSON.stringify(input));
  assert.equal((await submit(/需要复查/,false)).steps[3].answerOk,false);
  await by('studyExample').click();
  assert.equal(JSON.parse(await by('studyInput').inputValue()).probes[3].reply,'NEW');
  if(!process.argv[2])return;
  const fixture=JSON.parse(fs.readFileSync(process.argv[2],'utf8'));
  assert.equal(fixture.synthetic,true);
  await page.click('#studySources summary');
  for(const key of ['observed','injected']){
    const row=fixture[key];
    assert.ok(/^[a-f0-9-]{36}$/.test(row.job));
    await by('studyExample').click();
    await by('studyInput').fill(JSON.stringify(row.input));
    await by('studyJob').selectOption(row.job);
    await by('studyAdd').click();
    assert.equal(await page.locator('#studyChosen button').count(),1);
    await submit(row.passed?/符合本项标准/:/需要复查/,true);
  }
  await page.click('#studySources summary');
}
async function main(){
  const url=process.env.CW_TEST_URL, token=process.env.CW_ADMIN_TOKEN;
  assert.ok(/^http:\/\/127\.0\.0\.1:\d+$/.test(url) && token && process.env.CW_SOAK==='isolated');
  const browser=await chromium.launch({executablePath:process.env.CW_CHROME,headless:true});
  try {
    const page=await browser.newPage({viewport:{width:1366,height:940}});
    const errors=[];
    page.on('pageerror',e=>errors.push(e.name));
    page.setDefaultTimeout(9000);
    const by=id=>page.locator('#'+id);
    await page.goto(url);
    await by('token').fill(token);
    await page.click('#login button');
    await by('home').waitFor();
    await page.click('[data-go=evaluations]');
    await page.click('[data-step=evStudies]');
    await page.waitForSelector('#studyKind option[value=MEMORY_LIFECYCLE]',{state:'attached'});
    const modules=await page.locator('#studyKind option').evaluateAll(options=>options.map(x=>x.value));
    const required=['FACTS','MUTATIONS','DIALOGUE','FLOW','TERMINAL','TELEMETRY','MEDIA',
      'RELIABILITY','OPTIMIZATION','MEMORY_LIFECYCLE','QUALITY_CONTROL','JUDGE_CALIBRATION','SELECTION'];
    assert.deepEqual(modules.sort(),required.sort());
    for(const name of ['FACTS','MUTATIONS','DIALOGUE','FLOW','TERMINAL','TELEMETRY','MEDIA','MEMORY_LIFECYCLE','QUALITY_CONTROL','JUDGE_CALIBRATION']){
      await by('studyKind').selectOption(name);
      await by('studyFormat').click();
      await by('studySubmit').click();
      await by('studyResult').waitFor();
      await page.waitForSelector('#studyForm:not([inert])');
      assert.match(await page.locator('#studyResult h3').innerText(),name==='FACTS'?/需要复查/:/符合本项标准/);
    }
    const waitFile=page.waitForEvent('download');
    await by('studyExport').click();
    assert.match((await waitFile).suggestedFilename(),/^study-.*json$/);
    await by('studyKind').selectOption('MEMORY_LIFECYCLE');
    await checkLifecycle(page,by);
    await by('studyKind').selectOption('RELIABILITY');
    await page.click('#studySources summary');
    await by('studyAdd').click();
    await page.locator('#studyChosen button').click();
    assert.equal(await page.locator('#studyChosen button').count(),0);
    await page.click('[data-step=evPlans]');
    await by('evPlanForm').waitFor();
    await by('planRisk').selectOption('HIGH');
    assert.ok(await by('planRate').isDisabled());
    assert.equal(await by('planRate').inputValue(),'100');
    await page.locator('#planRows form').first().waitFor();
    for(const width of [1366,390]){
      await page.setViewportSize({width,height:840});
      for(const step of ['evStudies','evPlans']){
        await page.click('[data-step='+step+']');
        await by(step==='evStudies'?'studySubmit':'evPlanForm').waitFor();
        const dx=await page.evaluate(()=>document.documentElement.scrollWidth-innerWidth);
        assert.ok(dx<=2,step+' overflow '+dx);
      }
    }
    assert.deepEqual(errors,[]);
    console.log('PASS',modules.length,'modules, 10 example reports, memory correction,',
      process.argv[2]?'two paired memory replays,':'','export, ordered selection, schedule, admission and two widths');
  }finally{await browser.close();}
}
main().catch(error=>{console.error(error.name, error.message.slice(0,270));process.exitCode=1;});
