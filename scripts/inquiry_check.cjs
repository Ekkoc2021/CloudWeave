const {chromium}=require('playwright');
const assert=require('node:assert/strict');
(async()=>{
  const browser=await chromium.launch({headless:true,executablePath:process.env.CW_CHROME});
  const p=await browser.newPage({viewport:{width:1366,height:860}});
  const errors=[];
  p.on('pageerror',e=>errors.push(e.name));
  p.setDefaultTimeout(12000);
  try{
    const base = process.env.CW_TEST_URL || 'http://127.0.0.1:8186';
    assert(['http://127.0.0.1:8186','http://127.0.0.1:58900'].includes(base));
    await p.goto(base);
    await p.fill('#token',process.env.CW_ADMIN_TOKEN);
    await p.click('#login button');
    await p.click('nav [data-go=business]');
    await p.fill('#inquiryNumber','WO-OPEN');
    await p.click('#inquiryPanel button');
    await p.locator('#inquiryResult').filter({hasText:'已接单'}).waitFor();
    assert.equal(await p.textContent('#inquiryResult'),'WO-OPEN · 已接单 · v9');
    await p.fill('#inquiryNumber','WO-BAD');
    assert.equal(await p.textContent('#inquiryResult'),'');
    await p.setViewportSize({width:390,height:844});
    assert.ok(await p.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
    assert.deepEqual(errors,[]);
    console.log('PASS owner-only lookup UI and stale display clearance');
  }finally{await browser.close();}
})().catch(e=>{console.error(e);process.exitCode=1;});
