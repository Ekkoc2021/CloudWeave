// After intelligence_check.py and studio_check.py, with the optional isolated lab overlay.
const { chromium } = require('playwright');
const assert = require('node:assert/strict');
const root = 'http://127.0.0.1:8186';
(async () => {
  const browser = await chromium.launch({executablePath:process.env.CW_CHROME,headless:true});
  const page = await browser.newPage({viewport:{width:1366,height:900}});
  page.setDefaultTimeout(20000);
  const errors = [];
  page.on('pageerror',e=>errors.push(e.message));
  const by = id=>page.locator('#'+id);
  const fits = async()=>assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
  const headers = {Authorization:'Bearer '+process.env.CW_ADMIN_TOKEN};
  async function openDraft(prefix) {
    const drafts = await (await page.request.get(root+'/admin/agents',{headers})).json();
    const key = drafts.find(d=>d.agentKey.startsWith(prefix+'-')).agentKey;
    await by('drafts').locator('button').filter({hasText:key}).first().click();
    await page.waitForFunction(id=>document.querySelector('#key').value===id,key);
    return key;
  }
  try {
    await page.goto(root);
    await by('token').fill(process.env.CW_ADMIN_TOKEN);
    await page.click('#login button');
    await page.click('nav [data-go=edit]');
    await openDraft('route2');
    assert.equal(await by('skillMatch').inputValue(),'HYBRID');
    assert.ok((await by('routeEmbedding').inputValue()).startsWith('index-only-'));
    assert.ok(await by('routeFallback').isChecked());
    await by('testMessage').fill('S22 复通');
    await by('studioPreview').click();
    await page.waitForFunction(()=>document.querySelector('#studioStatus').textContent.includes('预检通过'));
    assert.equal(JSON.parse(await by('studioAnswer').textContent()).semanticAtRuntime,true);
    await by('studioRun').click();
    await page.waitForFunction(()=>document.querySelector('#studioStatus').textContent.startsWith('completed'));
    assert.match(await by('studioTimeline').innerText(),/fix-/);
    await openDraft('find1');
    assert.equal(await by('toolMatch').inputValue(),'VECTOR');
    await by('testMessage').fill('S22 复通');
    const inputs = {workOrderId:'WO-21',account:'C-9',filter:{regions:['west','east']}};
    await by('testInputs').fill(JSON.stringify(inputs));
    await by('studioRun').click();
    await page.waitForFunction(()=>document.querySelector('#studioStatus').textContent.startsWith('completed'));
    assert.match(await by('studioTimeline').innerText(),/工具命中 biz_joint/);
    await fits();
    await page.setViewportSize({width:390,height:850});
    await openDraft('handoff');
    const key = await by('childKey').inputValue();
    const id = await by('childRelease').inputValue();
    assert.ok(key.startsWith('multiobj-') && id.length===36);
    await by('expandAll').click();
    await by('childKey').selectOption('');
    assert.equal(await by('childRelease').inputValue(),'');
    await by('childKey').selectOption(key);
    await by('pinChild').click();
    await page.waitForFunction(uuid=>document.querySelector('#childRelease').value===uuid,id);
    await by('testInputs').fill(JSON.stringify(inputs));
    await by('testMessage').fill('S22 抢修');
    await by('studioRun').click();
    await page.waitForFunction(()=>document.querySelector('#studioStatus').textContent.startsWith('completed'));
    assert.match(await by('studioTimeline').innerText(),/已派发子任务 [a-f0-9-]{36}/);
    await fits();
    await by('toggleNav').click();
    await page.click('nav [data-go=capabilities]');
    await page.locator('#httpCenter summary').first().click();
    const option = by('httpRoute').locator('option').filter({hasText:'joint'}).first();
    await by('httpRoute').selectOption(await option.getAttribute('value'));
    assert.match(await by('httpBoundary').textContent(),/region.*\/filter\/regions\/\*/);
    await fits();
    assert.deepEqual(errors,[]);
    console.log('PASS semantic preview, live skill, tool selection, release re-pin, child receipt, ACL paths and widths');
  } catch(error) {
    console.error(errors, (await by('notice').textContent()).slice(0,140), await by('studioStatus').textContent());
    throw error;
  } finally {
    await browser.close();
  }
})().catch(error=>{console.error(error.message);process.exitCode=1;});
