'use strict';
const {chromium}=require('playwright');
const assert=require('node:assert/strict');
const {pathToFileURL}=require('node:url');
const {resolve}=require('node:path');

(async()=>{
  const browser=await chromium.launch({headless:true,executablePath:process.env.CW_CHROME});
  try{
    const page=await browser.newPage();
    const faults=[];
    page.on('pageerror',e=>faults.push(e.message));
    page.on('request',r=>{if(!r.url().startsWith('file:')) faults.push(r.url())});
    await page.goto(pathToFileURL(resolve(__dirname,'../docs/design.html')).href);
    page.setDefaultTimeout(3500);
    const keys=await page.locator('#list a').evaluateAll(ns=>ns.map(n=>n.hash));
    assert.ok(keys.length);
    const widths=[1440,960,390,320];
    for(const width of widths){
      await page.setViewportSize({width,height:920});
      const bad=await page.evaluate(hashes=>{
        const failures=[];
        for(const h of hashes){
          history.replaceState(null,'',h);render();
          document.querySelectorAll('main details').forEach(x=>x.open=true);
          if(!document.querySelector('h1')||document.querySelectorAll('.flow li').length<3||
             document.querySelectorAll('.proof').length<2||document.documentElement.scrollWidth>innerWidth+1)
             failures.push([h,document.documentElement.scrollWidth]);
        }
        return failures;
      },keys);
      assert.deepEqual(bad,[],String(width));
    }
    await page.locator('#menu').click();
    await page.fill('#filter','AgentSpec');
    assert.ok(await page.locator('#list a').count());
    await page.fill('#filter','not-a-real-query');
    assert.equal(await page.locator('#list a').count(),0);
    await page.fill('#filter','');
    await page.setViewportSize({width:1440,height:900});
    await page.evaluate(()=>{location.hash='start'});
    await page.waitForFunction(()=>document.querySelector('#list a[aria-current]')?.hash==='#start');
    await page.locator('footer a').last().click();
    await page.waitForFunction(()=>location.hash!=='#start');
    await page.evaluate(()=>{location.hash='journey'});
    await page.locator('.seqLayout button').last().click();
    assert.match(await page.locator('.seqLayout .proof').innerText(),/续读/);
    await page.evaluate(()=>{location.hash='tool-review'});
    const step=label=>page.locator('#extra').getByRole('button',{name:label,exact:true}).click();
    for(const label of ['甲同意','乙同意','到期'])await step(label);
    assert.match(await page.locator('#extra .flow').innerText(),/EXPIRED/);
    for(const label of ['重新推演','甲同意','乙同意','本人确认并通过准入','未选中该工具'])await step(label);
    assert.match(await page.locator('#extra .proof').innerText(),/不能推断/);
    // EXTRA UI
    assert.deepEqual(faults,[]);
    console.log('PASS',keys.length,'chapters × four widths, route, navigation, search, offline');
  }finally{await browser.close()}
})().catch(e=>{console.error(e);process.exitCode=1});
