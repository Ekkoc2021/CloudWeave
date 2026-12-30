'use strict';
// Local teaching lab only. This script must not contact an external provider or create accounts.
const {chromium}=require('playwright');
const {resolve}=require('node:path');
const {pathToFileURL}=require('node:url');
const assert=require('node:assert/strict');

(async()=>{
  const browser=await chromium.launch({headless:true,executablePath:process.env.CW_CHROME});
  try{
    const page=await browser.newPage();
    const errors=[];
    page.on('pageerror',error=>errors.push(error.message));
    await page.route(/^https?:/,route=>{errors.push('Unexpected request');return route.abort();});
    await page.goto(pathToFileURL(resolve(__dirname,'../docs/identity-federation.html')).href);
    for(const kind of ['oidc','ldap','sync']){
      await page.click('[data-kind="'+kind+'"]');
      assert.equal(await page.locator('#flow li').count(),4);
      assert.match(await page.innerText('#source'),/Federation/);
      let correct=0;
      for(const choice of await page.locator('#answers button').all()){
        await choice.click();
        if(await page.getAttribute('#reply','data-ok')==='yes')correct++;
        assert.ok((await page.innerText('#reply')).length>10);
      }
      assert.equal(correct,1);
    }
    await page.locator('#setup summary').first().click();
    await page.locator('#setup summary').last().click();
    for(const width of [1440,960,390,320]){
      await page.setViewportSize({width,height:900});
      assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'width '+width);
    }
    assert.deepEqual(errors,[]);
    console.log('PASS OIDC, LDAP, sync, 9 answers, expanded setup, offline, 1440/960/390/320');
  }finally{await browser.close();}
})().catch(error=>{console.error(error);process.exitCode=1;});
