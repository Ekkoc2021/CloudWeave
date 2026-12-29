// Only the isolated, synthetic HTTP fixture. Run after evaluation_admission_check.py.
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
    page.on('pageerror',e=>errors.push(e.name));
    page.setDefaultTimeout(9000);
    const by=id=>page.locator('#'+id);
    await page.goto(url);
    await by('token').fill(token);
    await page.click('#login button');
    await by('home').waitFor();
    await page.click('[data-go=evaluations]');
    await page.click('[data-step=evStudies]');
    await page.waitForSelector('#studyKind option[value=MEDIA]',{state:'attached'});
    assert.equal(await page.locator('#studyKind option').count(),9);
    for(const name of ['FACTS','MUTATIONS','DIALOGUE','FLOW','TERMINAL','TELEMETRY','MEDIA']){
      await by('studyKind').selectOption(name);
      await by('studyFormat').click();
      await by('studySubmit').click();
      await by('studyResult').waitFor();
      assert.match(await page.locator('#studyResult h3').innerText(),name==='FACTS'?/需要复查/:/符合本项标准/);
    }
    const waitFile=page.waitForEvent('download');
    await by('studyExport').click();
    assert.match((await waitFile).suggestedFilename(),/^study-.*json$/);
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
    console.log('PASS 9 modules, 7 example reports, export, ordered selection, schedule, admission and two widths');
  }finally{await browser.close();}
}
main().catch(error=>{console.error(error.name, error.message.slice(0,270));process.exitCode=1;});
