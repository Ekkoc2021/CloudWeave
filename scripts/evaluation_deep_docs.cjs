'use strict';
const assert=require('node:assert/strict');
const path=require('node:path');
const fs=require('node:fs');
const {pathToFileURL}=require('node:url');
const {chromium}=require('playwright');
(async()=>{
 const browser=await chromium.launch({headless:true,executablePath:process.env.CW_CHROME});
 try{
  const page=await browser.newPage();
  const errors=[];
  page.on('pageerror',e=>errors.push(e.name));
  await page.route(/^https?:/,r=>{errors.push('external request');return r.abort();});
  const docs=path.resolve(__dirname,'../docs');
  const last=Number(process.argv[2]||54);
  for(const key of ['roadmap',...Array.from({length:last-47},(_,i)=>48+i),...(last>=54?['alerts','business']:[])]){
   const file=path.resolve(docs,'evaluation-'+key+'.html');
   for(const width of [1366,390,320]){
    await page.setViewportSize({width,height:870});
    await page.goto(pathToFileURL(file).href);
    const ids=await page.locator('[id]').evaluateAll(nodes=>nodes.map(n=>n.id));
    assert.equal(new Set(ids).size,ids.length);
    if(key==='roadmap')assert.equal(await page.locator('article').count(),19);
    if(key==='business'){
      const slider=page.locator('#violations');
      await slider.fill('35');
      assert.match(await page.locator('#bound').innerText(),/9\.89%|9\.90%/);
      await page.locator('#sentences button').last().click();
      assert.match(await page.locator('#compared').innerText(),/漏检/);
      await page.locator('#speeches button').nth(1).click();
      assert.match(await page.locator('#speech').innerText(),/1.28%/);
    }
    if(key===54){
      const bars=page.locator('#timeline button');
      assert.equal(await bars.count(),60);
      await bars.nth(38).click();
      assert.match(await page.locator('#moment').innerText(),/第 39 分钟/);
      await page.locator('#turns').fill('2');
      assert.match(await page.locator('#capacityResult').innerText(),/每秒/);
    }
    if(last>=54)assert.doesNotMatch(await page.locator('body').innerText(),/@@[A-Za-z0-9_]+@@/);
    if(key===48){
      const out=page.locator('#answer');
      assert.match(await out.innerText(),/必须仲裁.*未通过/);
      await page.selectOption('#s0','5');
      assert.match(await out.innerText(),/4.5 分/);
      await page.selectOption('#s3','0');
      assert.match(await out.innerText(),/需要仲裁/);
    }
    await page.locator('details').evaluateAll(ns=>ns.forEach(n=>n.open=true));
    assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),key+' overflow '+width);
    for(const link of await page.locator('a[href]').evaluateAll(ns=>ns.map(n=>n.getAttribute('href')))){
     const [url,id]=link.split('#');
     if(!url){assert.ok(ids.includes(id),link);continue;}
     if(/^https?:/.test(url))continue;
     const dest=path.resolve(docs,url);
     assert.ok(fs.existsSync(dest),link);
     if(id)assert.ok(fs.readFileSync(dest,'utf8').includes('id="'+id+'"'),link);
    }
   }
   console.log('PASS offline',key,'1366/390/320, links, ids');
  }
  assert.deepEqual(errors,[]);
 }finally{await browser.close();}
})().catch(e=>{console.error(e.message);process.exitCode=1;});
