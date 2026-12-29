// Offline phone and desktop regression. Drive both traces and every minute on all four axes.
const {chromium}=require('playwright');
const assert=require('node:assert/strict');
const path=require('node:path');
const fs=require('node:fs');
const {pathToFileURL}=require('node:url');

(async()=>{
  const browser=await chromium.launch({executablePath:process.env.CW_CHROME,headless:true});
  try {
    const page=await browser.newPage({offline:true});
    const errors=[];
    page.on('pageerror',err=>errors.push(err.message));
    page.on('request',r=>{if(!r.url().startsWith('file:'))errors.push('network')});
    const root=path.resolve(__dirname,'../docs');
    await page.goto(pathToFileURL(path.join(root,'billing-tail.html')).href);
    page.setDefaultTimeout(6500);
    const refs=await page.locator('a').evaluateAll(a=>a.map(n=>n.getAttribute('href')));
    for(const link of refs){
      const [name,id]=link.split('#');
      const file=path.resolve(root,name||'billing-tail.html');
      assert.ok(fs.existsSync(file),link);
      if(id)assert.ok(fs.readFileSync(file,'utf8').includes('id="'+id+'"'),link);
    }
    const stats=JSON.parse(fs.readFileSync(path.join(root,'verification/billing-tail.json'),'utf8'));
    for(const width of [1366,768,390,320]){
      await page.setViewportSize({width,height:900});
      await page.locator('details').evaluateAll(nodes=>nodes.forEach(n=>n.open=true));
      for(const id of ['control','init','natural']){
        await page.click('#'+id);
        await page.click('#traceChart button:first-child');
        await page.click('#jump');
        const data=id==='control'?stats.control:id==='init'?stats.trials[3]:stats.endurance;
        assert.ok((await page.innerText('#point')).includes('最长已等 '+data.monitor.maxWait+' ms'));
        assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'overflow '+width);
      }
      for(const key of ['client','db','q','lock']){
        await page.selectOption('#clock',key);
        assert.equal(await page.locator('#longChart button').count(),65);
        await page.click('#old');
        assert.match(await page.innerText('#window'),/第 52 分钟/);
        await page.click('#worst');
        await page.evaluate(()=>{
          document.querySelectorAll('#longChart button').forEach((b,i)=>{
            b.click();
            if(!document.querySelector('#window').textContent.startsWith('第 '+(i+1)+' 分钟'))
              throw Error('bad index');
          });
        });
      }
    }
    assert.doesNotMatch(await page.innerText('main'),/undefined|NaN|FINDING|DECISION|RELEASE|SPEECH/);
    assert.deepEqual(errors,[]);
    console.log('PASS offline billing lab, links, three traces and 65 × 4 windows at 1366/768/390/320');
  } finally {
    await browser.close();
  }
})().catch(e=>{console.error(e);process.exitCode=1});
