'use strict';
// All cases are synthetic. No login, model access, external navigation or persistent browser profile.
const assert=require('node:assert/strict');
const {chromium}=require('playwright');
const {resolve}=require('node:path');
const fs=require('node:fs');
const {pathToFileURL}=require('node:url');
const hosted=process.env.CW_LESSON_ORIGIN;
if(hosted)assert.match(hosted,/^http:\/\/127\.0\.0\.1:\d+$/);
const base=hosted?hosted+'/learn/outcomes.html':pathToFileURL(resolve(__dirname,'../docs/outcomes.html')).href;
const cases={
  week:['4','09:23','0','缺少恢复依据，只通报进展','新操作重新授权并申请','该单带时间的业务回执'],
  'week/B':['6','11:18','1','继续观察并核对客户确认','新操作重新授权并申请','该单带时间的业务回执'],
  month:['JOINT_DENIED','0','B','1800','300','停止候选新流量并核查越权与在途请求'],
  'month/B':['OBJECT_DENIED','0','C','450','900','暂缓发布，重新绑定题集并评测'],
  career:['2','1','5','504','9','阻断，核查越权与回退条件'],
  'career/B':['3','2','7','-504','10','阻断，核查越权与回退条件']
};
const widths=[1440,940,390,320];
async function run(browser){
  const context=await browser.newContext({offline:!hosted,acceptDownloads:true,serviceWorkers:'block'});
  const page=await context.newPage(),errors=[];
  page.setDefaultTimeout(4000);
  page.on('pageerror',e=>errors.push(e.message));
  page.on('console',e=>{if(e.type()==='error')errors.push(e.text());});
  await page.route(/^https?:/,r=>{
    const req=r.request();
    if(hosted&&req.url().split('#')[0]===base&&req.method()==='GET'&&!req.headers().authorization)return r.continue();
    errors.push('unexpected request');return r.abort();
  });
  const by=id=>page.locator('#'+id);
  const primary=()=>page.locator('#buttons .go').click();
  async function go(path){
    const url=base+'#'+path;
    await page.goto(url);
    await page.waitForFunction(key=>document.getElementById('back').hash==='#'+key.split('/')[0]&&
      document.querySelector('#papers [aria-pressed=true]').textContent.startsWith(key.endsWith('/B')?'B':'A'),path);
  }
  async function fit(){
    for(const width of widths){
      await page.setViewportSize({width,height:800});
      assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'overflow '+page.url()+' '+width);
    }
  }
  async function fill(values){
    for(const [i,v] of values.entries()){
      const field=by('q'+i);
      if(await field.evaluate(e=>e.tagName==='SELECT'))await field.selectOption(v);
      else await field.fill(v);
    }
  }
  async function speak(){
    await primary();
    assert.ok(await by('error').isVisible());
    for(let i=0;i<3;i++){
      await by('speech').fill('合成回答 <b>原文</b> #'+i);
      assert.equal(await by('summary').count(),0);
      await primary();
    }
    assert.match(await page.innerText('#work'),/<b>原文<\/b>/);
    assert.ok(await by('rating0').isDisabled());
  }
  async function report(){
    const download=page.waitForEvent('download');
    await primary();
    const file=await download;
    const contents=fs.readFileSync(await file.path(),'utf8');
    await file.delete();
    return contents;
  }
  await go('week');
  await primary();
  assert.ok(await by('error').isVisible());
  await by('q0').fill('4');
  await by('q1').fill('28:81');
  await primary();
  assert.match(await page.innerText('#error'),/24 小时/);
  await go('month');
  assert.equal(await by('q0').inputValue(),'');
  await go('week');
  assert.equal(await by('q1').inputValue(),'28:81');
  for(const [path,answers] of Object.entries(cases)){
    await go(path);
    await fit();
    await fill(answers);
    await primary();
    await speak();
    assert.match(await page.innerText('#summary'),/客观题 6\/6/);
    await by('reviewer').selectOption('自评');
    for(let i=0;i<3;i++)await by('rating'+i).selectOption('符合');
    assert.match(await page.innerText('#summary'),/符合 0\/3/);
    for(let i=0;i<3;i++)await by('note'+i).fill('合成复核依据 '+i);
    assert.match(await page.innerText('#summary'),/符合 3\/3/);
    await page.locator('#work details summary').first().click();
    const links=await page.locator('.correction a').evaluateAll(as=>as.map(a=>a.getAttribute('href')));
    assert.equal(links.length,6);
    for(const href of links){
      const [,name,day]=href.match(/^learn\.html#(week|month|career)\/(\d+)$/);
      assert.equal(name,path.split('/')[0]);
      assert.ok(day>=1&&day<={week:7,month:30,career:45}[name]);
    }
    await fit();
    const body=await report();
    assert.match(body,/已核 3\/3，符合 3\/3/);
    assert.ok(body.includes('合成回答 <b>原文</b> #2')&&body.includes('合成复核依据 2'));
    await by('reviewer').selectOption('同伴复核');
    assert.equal(await by('note0').inputValue(),'');
    assert.match(await page.innerText('#summary'),/已核 0\/3/);
  }
  await go('month');
  page.once('dialog',d=>d.accept());
  await page.getByText('清除本卷并重练',{exact:true}).click();
  await fill(['ALLOW','1','C','300','1800','立即扩大灰度']);
  await by('assist').check();
  await primary();
  for(let i=0;i<3;i++)await page.getByText('暂不会，留作补练',{exact:true}).click();
  assert.match(await page.innerText('#summary'),/辅助练习 · 客观题 0\/6/);
  assert.equal(await page.locator('.correction .wrong').count(),6);
  await by('reviewer').selectOption('自评');
  assert.equal(await page.locator('#rating0 option[value="符合"]').count(),0);
  await go('month/B');
  assert.match(await page.innerText('#summary'),/客观题 6\/6/);
  await page.reload();
  assert.equal(await by('q0').inputValue(),'');
  assert.equal(await page.evaluate(()=>localStorage.length+sessionStorage.length),0);
  assert.deepEqual(errors,[]);
  console.log('PASS six cases / 36 judgments, six negative checks, drafts, assistance, oral review, reset, export, four widths, '+(hosted?'hosted':'offline'));
  await context.close();
}
(async()=>{
  const browser=await chromium.launch({headless:true,executablePath:process.env.CW_CHROME});
  try{await run(browser);}finally{await browser.close();}
})().catch(e=>{console.error(e);process.exitCode=1;});
