'use strict';
// Tests the web and file editions. No credentials, model calls, remote navigation or run data.
const {chromium}=require('playwright');
const assert=require('node:assert/strict');
const {resolve}=require('node:path');
const {pathToFileURL}=require('node:url');
const {CW_TEST_URL:base,CW_CHROME:chrome,CW_SOAK}=process.env;
const docs=['learn','architecture-lab','outcomes','trace-lab','interview','guide','quality-center','agent-api-delivery',
  'billing-tail','telecom-preview','telecom-cases','evaluation-start','evaluation-scenarios',
  'identity-lab','identity-workspaces','identity-federation','telecom-identity','operations-lab'];

async function trace(page){
  const expected={ok:12,deny:2,cut:13};
  for(const [name,total] of Object.entries(expected)){
    await page.click('[data-case="'+name+'"]');
    assert.equal(await page.locator('#route button').count(),total);
    const record=await page.innerText('#record');
    const key=record.match(/幂等键 ([^ ]+)/)[1];
    assert.match(key,/^[a-zA-Z0-9._-]{8,128}$/);
    assert.ok((await page.innerText('#evidence')).includes(key));
    if(name!=='deny'){
      const seq=await page.locator('#route button').evaluateAll(nodes=>nodes.map(x=>x.dataset.step));
      assert.deepEqual(seq.slice(6,11),['generation','tool.search','choose','tool','quality']);
      assert.match(record,/runId 为 [a-f0-9-]{36}/);
      assert.match(record,/seq 1/);
    }
    for(let i=0;i<total;i++){
      await page.locator('#route button').nth(i).click();
      assert.match(await page.innerText('#method'),/\.java → /);
      for(const option of [0,1]){
        await page.locator('#answers button').nth(option).click();
        if(await page.getAttribute('#feedback','data-correct')==='yes')break;
      }
      assert.equal(await page.getAttribute('#feedback','data-correct'),'yes');
    }
    assert.match(await page.innerText('#score'),/全部通过/);
  }
  for(const size of [1440,960,390,320]){
    await page.setViewportSize({width:size,height:900});
    assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'overflow '+size);
  }
}
async function verify(browser){
  const page=await browser.newPage({viewport:{width:1440,height:930},serviceWorkers:'block'});
  const issues=[];
  page.setDefaultTimeout(8000);
  page.on('pageerror',e=>issues.push('page error '+e.message.slice(0,90)));
  page.on('console',m=>{if(m.type()==='error'&&/content security|CSP|inline script/i.test(m.text()))issues.push('policy '+m.text().slice(0,95));});
  await page.route(/^https?:/,route=>{
    const req=route.request();
    if(req.url().startsWith(base+'/learn/')&&req.method()==='GET'&&!req.headers().authorization)return route.continue();
    issues.push('unexpected request '+new URL(req.url()).pathname);
    return route.abort();
  });
  const location=pathToFileURL(resolve(__dirname,'../docs/trace-lab.html')).href;
  await page.goto(location);
  await trace(page);
  assert.deepEqual(issues,[]);
  console.log('PASS file edition, normal/denied/interrupted paths, 27 decisions, four viewport sizes');
  if(!base)return;
  assert.ok(CW_SOAK==='isolated'&&/^http:\/\/127\.0\.0\.1:\d+$/.test(base));
  const get=suffix=>fetch(base+suffix,{redirect:'error'});
  const status=await (await get('/learn/status')).json();
  if(process.argv.includes('--disabled')){
    assert.equal(status.enabled,false);
    assert.equal((await get('/learn/learn.html')).status,404);
    const consolePage=await browser.newPage();
    const check=consolePage.waitForResponse(r=>r.url()===base+'/learn/status');
    await consolePage.goto(base);
    await check;
    assert.ok(await consolePage.isVisible('#login'));
    assert.ok(!await consolePage.isVisible('#entry .entryLearn'));
    await consolePage.close();
    console.log('PASS disabled deployment, no public lesson, login still visible');
    return;
  }
  assert.equal(status.enabled,true);
  assert.equal((await get('/admin/agents')).status,401);
  for(const path of ['/learn/guide.md','/learn/app.js','/learn/application.yml','/lessons/guide.html',
      '/learn/verification/quality-live.json','/learn/unlisted.html']){
    assert.ok([401,403,404].includes((await get(path)).status),path);
  }
  const consoleCsp=(await get('/')).headers.get('content-security-policy');
  assert.ok(consoleCsp.includes("default-src 'self'")&&!consoleCsp.includes('unsafe-inline'));
  await page.setViewportSize({width:1440,height:920});
  for(const name of docs){
    const res=await page.goto(base+'/learn/'+name+'.html');
    assert.equal(res.status(),200,name);
    assert.ok(res.headers()['content-security-policy']?.includes("connect-src 'none'"),name);
    assert.equal(res.headers()['referrer-policy'],'no-referrer');
    assert.deepEqual(issues,[],name+' '+issues.join(' / '));
    if(name==='learn')await page.waitForSelector('#topic:not(:empty)');
    if(name==='architecture-lab'){
      await page.waitForSelector('#exam fieldset');
      await page.locator('#presets button').nth(2).click();
      assert.match(await page.innerText('#result'),/50 单/);
      await page.locator('a[href="#offline-source"]').first().click();
      await page.waitForSelector('dialog[open] code');
    }
    if(name==='interview')await page.waitForSelector('#nodes [data-step]',{state:'attached'});
    if(name==='operations-lab'){
      for(const [index,expected] of [5,2,1,2,4,3].entries()){
        await page.locator('#choices button').nth(index).click();
        assert.equal(await page.locator('#rail .ok').count(),expected);
        assert.ok(await page.innerText('#explain'));
      }
      await page.locator('details').evaluateAll(rows=>rows.forEach(d=>{d.open=true;}));
      for(const width of [1440,940,390,320]){
        await page.setViewportSize({width,height:900});
        assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
      }
    }
    if(name==='telecom-identity'){
      for(const [index,expected] of [5,1,2,3,4].entries()){
        await page.locator('#cases button').nth(index).click();
        assert.equal(await page.locator('#path .yes').count(),expected);
        assert.ok(await page.innerText('#why'));
      }
      await page.locator('details').evaluateAll(rows=>rows.forEach(d=>{d.open=true;}));
      for(const width of [1440,940,390,320]){
        await page.setViewportSize({width,height:900});
        assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
      }
    }
    if(name==='identity-lab'){
      for(const [index,expected] of [4,1,2,3,0].entries()){
        await page.locator('#cases button').nth(index).click();
        assert.equal(await page.locator('#path .yes').count(),expected);
        assert.ok(await page.innerText('#answer'));
      }
      for(const width of [1440,390,320]){
        await page.setViewportSize({width,height:900});
        assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
      }
    }
    if(name==='quality-center'){
      await page.locator('a[href="#offline-source"]').first().click();
      await page.waitForSelector('dialog[open] code');
      assert.ok((await page.innerText('dialog[open] code')).length>2);
    }
    if(name==='trace-lab')await trace(page);
  }
  assert.deepEqual(issues,[]);
  console.log('PASS '+docs.length+' hosted lessons, isolated page policies, no credentials or external requests, repository references');
}
(async()=>{
  const browser=await chromium.launch({executablePath:chrome,headless:true});
  try{await verify(browser);}finally{await browser.close();}
})().catch(e=>{console.error(e.stack.slice(0,920));process.exitCode=1;});
