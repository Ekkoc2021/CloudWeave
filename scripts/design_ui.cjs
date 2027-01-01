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
    await page.evaluate(()=>{location.hash='database/cw_invocation'});
    await page.locator('#detail h3').waitFor();
    const nTables=await page.locator('#results button').count();
    assert.equal(nTables,82);
    assert.match(await page.locator('#detail h3').innerText(),/cw_invocation/);
    await page.locator('#detail .erd a[href="#database/cw_run"]').first().click();
    await page.waitForFunction(()=>location.hash.endsWith('/cw_run')&&document.querySelector('#detail h3').textContent.includes('cw_run'));
    const counts=await page.evaluate(()=>{
      const buttons=[...document.querySelectorAll('#results button')];
      let n=0;
      for(const b of buttons){
        b.click();
        const el=document.querySelector('#detail');
        if(!el.querySelector('h3').textContent.includes(b.dataset.row))throw Error(b.dataset.row);
        n+=el.querySelectorAll('tbody tr').length;
      }
      return n;
    });
    assert.equal(counts,746);
    await page.locator('#extra input').fill('idem_key');
    assert.ok(await page.locator('[data-row=cw_run]').count());
    await page.locator('#extra input').fill('missing-xxx');
    assert.equal(await page.locator('#detail h3').count(),0);
    await page.evaluate(()=>{location.hash='api'});
    await page.waitForFunction(()=>document.querySelector('#detail h3')?.innerText.includes('/invoke'));
    assert.equal(await page.locator('#results button').count(),220);
    await page.locator('#extra input').fill('management.openapi.json');
    assert.equal(await page.locator('#results button').count(),113);
    await page.locator('#extra input').fill('/admin/models/capacity/pool');
    assert.equal(await page.locator('#results button').count(),2);
    assert.match(await page.locator('#detail').innerText(), /OWNER/);
    await page.locator('#extra input').fill('SCIM');
    await page.locator('#results button').first().click();
    assert.match(await page.locator('#detail').innerText(),/SCIM/);
    await page.locator('#extra input').fill('GET /v1/inbox/messages');
    assert.match(await page.locator('#detail').innerText(),/management\.openapi\.json/);
    await page.locator('#extra input').fill('POST /v1/console/logout');
    assert.equal(await page.locator('#results button').count(),1);
    assert.match(await page.locator('#detail').innerText(), /ConsoleExit\.leave/);
    await page.locator('#extra input').fill('POST /identity/v1/console/logout');
    assert.equal(await page.locator('#results button').count(),0);
    await page.locator('#extra input').fill('PUT /admin/agents/{key}');
    await page.locator('#detail summary').filter({hasText:'请求正文'}).first().click();
    await page.locator('#detail summary').filter({hasText:'查看 In_AgentSpec'}).click();
    await page.locator('#detail .wire pre').filter({hasText:'timeoutSeconds'}).first().waitFor();
    await page.locator('#extra input').fill('/admin/knowledge-bases/preview');
    assert.match(await page.locator('#detail').innerText(), /multipart/);
    await page.locator('#extra input').fill('management.openapi.json');
    assert.equal(await page.locator('#results button').count(),113);
    await page.evaluate(()=>{
      for(const button of document.querySelectorAll('#results button')){
        button.click();
        if(!document.querySelector('#detail details'))throw Error('No schema: '+button.textContent);
      }
    });
    await page.evaluate(()=>{location.hash='flow-resume'});
    await step('回执错放');
    assert.match(await page.locator('#extra .proof').innerText(),/不能验收/);
    await step('范围先回');
    assert.match(await page.locator('#extra .proof').innerText(),/按槽位/);
    await page.evaluate(()=>{location.hash='blind-calibration'});
    const votes=page.locator('#extra select');
    await votes.nth(4).waitFor();
    assert.match(await page.locator('#extra .proof').innerText(),/交第三人/);
    await votes.nth(0).selectOption('5');
    assert.ok(await votes.nth(4).isDisabled());
    assert.match(await page.locator('#extra .proof').innerText(),/4.5 分/);
    await page.evaluate(()=>{location.hash='carrier'});
    for(const label of ['仍需要业务状态回执','按拒绝负例核对零调用','隔离批次分别验收'])await step(label);
    assert.match(await page.locator('#extra .proof').innerText(),/成立 3 项/);
    await step('重新练习');
    await step('允许合并放行');
    assert.match(await page.locator('#extra .proof').innerText(),/成立 0 项/);
    await page.evaluate(()=>{location.hash='load-incident'});
    await page.locator('#extra input[type=range]').waitFor();
    assert.match(await page.locator('#extra .proof').innerText(),/2518 ms/);
    await page.locator('#extra input').press('Home');
    assert.match(await page.locator('#extra .proof').innerText(),/第 1 分钟/);
    const keywordTargets={
      '供应商二开':'extend-provider','并行评测':'flow-audit','回执错放':'flow-resume','交付评审':'carrier','专线交付':'carrier','二开':'extend-provider',
      '接口契约':'api','分钟图':'load-incident','65 分钟':'load-incident','300':'load-incident',
      '模型供应商':'extend-provider','stream=true':'protocol','cw_invocation_vote':'database',
      '双签':'tool-review','校准':'crosswalk'
    };
    for(const [keyword,target] of Object.entries(keywordTargets)){
      await page.fill('#filter',keyword);
      assert.equal(await page.locator('#list a[href="#'+target+'"]').count(),1,keyword);
    }
    await page.fill('#filter','双签');
    await page.locator('#list a[href="#tool-review"]').click();
    await step('重新推演');
    await step('甲同意');
    assert.equal(await page.inputValue('#filter'),'双签');
    for(const label of ['乙同意','切换发布版','回滚到原版'])await step(label);
    assert.match(await page.locator('#extra .proof').innerText(),/deployment_version/);
    await step('上一步');
    assert.ok(await page.getByRole('button',{name:'回滚到原版'}).isVisible());
    await page.locator('#extra a[href="#database/cw_invocation_use"]').click();
    await page.waitForFunction(()=>document.querySelector('#detail h3')?.innerText.includes('cw_invocation_use'));
    await page.goBack();
    await page.getByRole('button',{name:'回滚到原版'}).waitFor();
    assert.equal(await page.inputValue('#filter'),'双签');
    await page.locator('#clearQuery').click();
    await page.evaluate(()=>{location.hash='flow-audit'});
    await page.locator('.jumpLinks a[href="#flow-resume/lab"]').click();
    await step('回执错放');
    assert.match(await page.locator('#extra .proof').innerText(),/不能验收/);
    await page.evaluate(()=>{location.hash='api/lab'});
    await page.waitForFunction(()=>document.querySelector('#detail')?.innerText.includes('OUTPUT_MODE_NOT_ALLOWED'));
    await page.setViewportSize({width:390,height:844});
    await page.evaluate(()=>{location.hash='load-incident/lab'});
    for(const [label,n] of [['前一分钟',938],['定位峰值',2518],['后一分钟',962]]){
      await step(label);
      assert.ok((await page.locator('#extra .proof').innerText()).includes('P99 '+n+' ms'));
    }
    await page.evaluate(()=>{location.hash='crosswalk/lab'});
    await page.locator('#results button').first().waitFor();
    assert.equal(await page.locator('#results button').count(),51);
    await page.locator('#extra input').fill('校准');
    await page.locator('#detail a').click();
    await page.waitForFunction(()=>location.hash==='#blind-calibration');
    const lesson=pathToFileURL(resolve(__dirname,'../docs/learn.html')).href;
    await page.goto(lesson);
    await page.locator('a[href="design.html"]').first().waitFor();
    assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
    // EXTRA UI
    assert.deepEqual(faults,[]);
    console.log('PASS',keys.length,'chapters × four widths, route, navigation, search, offline');
  }finally{await browser.close()}
})().catch(e=>{console.error(e);process.exitCode=1});
