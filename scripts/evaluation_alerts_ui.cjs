// Read-only browser acceptance after evaluation_alerts.py on the same isolated server.
'use strict';
const {chromium}=require('playwright');
const assert=require('node:assert/strict');

async function inspect(browser,url,key,reviewer){
  assert.ok(key);
  const page=await browser.newPage({viewport:{width:1366,height:880}});
  const errors=[];
  page.on('pageerror',e=>errors.push(e.name));
  page.setDefaultTimeout(10000);
  try {
    await page.goto(url);
    await page.locator('#token').fill(key);
    await page.click('#login button');
    await page.locator('#home').waitFor();
    await page.click('[data-go=evaluations]');
    await page.click('[data-step=evAlerts]');
    const box=page.locator('#evAlerts');
    await box.locator('#evAlertCreate').waitFor();
    const target=box.locator('#evAlertList button').filter({
      hasText:reviewer?/同项目复核 · 复核关闭/:/我的 · 复核关闭/
    }).first();
    await target.click();
    const detail=box.locator('#evAlertDetail');
    await detail.locator('ol').waitFor();
    const content=await detail.innerText();
    assert.match(content,/退回再测/);
    assert.match(content,/最近一次核验 · 通过/);
    assert.match(content,/最低分 100\.0%/);
    assert.equal(content.includes('来源批次'),!reviewer);
    assert.equal(content.includes('privateFiber'),!reviewer);
    if(reviewer){
      assert.equal(await detail.locator('button').count(),0);
      assert.ok(!/[a-f0-9-]{36}/i.test(content));
    }
    for(const width of [1366,390,320]){
      await page.setViewportSize({width,height:840});
      const extra=await page.evaluate(()=>document.documentElement.scrollWidth-innerWidth);
      assert.ok(extra<=2,'overflow '+width+' '+extra);
    }
    await page.click('[data-step=evSuite]');
    await page.waitForFunction(()=>!document.getElementById('evAlerts').childElementCount);
    assert.deepEqual(errors,[]);
  }finally{
    await page.close();
  }
}
(async()=>{
  const url=process.env.CW_TEST_URL;
  assert.ok(process.env.CW_SOAK==='isolated'&&/^http:\/\/127\.0\.0\.1:\d+$/.test(url));
  const browser=await chromium.launch({headless:true,executablePath:process.env.CW_CHROME});
  try {
    await inspect(browser,url,process.env.CW_ADMIN_TOKEN,false);
    await inspect(browser,url,process.env.CW_REVIEW_TOKEN,true);
    console.log('PASS alert history, reviewer redaction, clear on leave and 1366/390/320');
  }finally{await browser.close();}
})().catch(e=>{console.error(e.name, e.message.slice(0,160));process.exitCode=1;});
